# Hosting on AWS — End-to-End DevOps Guide

Deploy this Java Redis-compatible cache to AWS using **EKS** (Elastic Kubernetes Service — the AWS equivalent of Azure AKS), **ECR** for container images, **GitHub Actions** for CI/CD, **Terraform** for infrastructure-as-code, and standard observability add-ons.

> Note: You wrote "AWS AKS" — AKS is Azure. On AWS the managed Kubernetes service is **EKS**. This guide uses EKS.

> Budget note: You have 200 free credits. An EKS control plane costs ~$0.10/hr (~$73/mo) plus worker nodes. A cheaper alternative (ECS Fargate or App Runner) is noted at the bottom — read that first if you want to stretch credits.

---

## 0. Prerequisites

Install locally:
- AWS CLI v2 — `aws --version`
- Docker Desktop — `docker --version`
- kubectl — `kubectl version --client`
- eksctl — `eksctl version`
- Helm 3 — `helm version`
- Terraform ≥ 1.6 — `terraform version`
- GitHub CLI (optional) — `gh --version`

Create an AWS IAM user `deployer` with `AdministratorAccess` (tighten later), then:
```powershell
aws configure
# Access key, secret, region = us-east-1, output = json
```

Set variables you'll reuse:
```powershell
$env:AWS_REGION   = "us-east-1"
$env:AWS_ACCOUNT  = (aws sts get-caller-identity --query Account --output text)
$env:APP_NAME     = "cache"
$env:CLUSTER_NAME = "cache-eks"
$env:ECR_REPO     = "$env:AWS_ACCOUNT.dkr.ecr.$env:AWS_REGION.amazonaws.com/$env:APP_NAME"
```

---

## 1. Container Registry (ECR)

```powershell
aws ecr create-repository `
  --repository-name $env:APP_NAME `
  --image-scanning-configuration scanOnPush=true `
  --encryption-configuration encryptionType=AES256
```

Enable lifecycle policy (keep last 10 images):
```powershell
aws ecr put-lifecycle-policy --repository-name $env:APP_NAME --lifecycle-policy-text '{
  "rules":[{"rulePriority":1,"description":"keep 10","selection":{
    "tagStatus":"any","countType":"imageCountMoreThan","countNumber":10
  },"action":{"type":"expire"}}]
}'
```

Test push locally:
```powershell
aws ecr get-login-password --region $env:AWS_REGION | docker login --username AWS --password-stdin $env:ECR_REPO
docker build -t ${env:APP_NAME}:local .
docker tag  ${env:APP_NAME}:local ${env:ECR_REPO}:v0.0.1
docker push ${env:ECR_REPO}:v0.0.1
```

---

## 2. Infrastructure with Terraform

Create `infra/` with these files.

### `infra/main.tf`
```hcl
terraform {
  required_version = ">= 1.6"
  required_providers {
    aws = { source = "hashicorp/aws", version = "~> 5.60" }
  }
  backend "s3" {
    bucket = "cache-tfstate-REPLACEME"   # create this bucket first
    key    = "eks/terraform.tfstate"
    region = "us-east-1"
  }
}

provider "aws" { region = var.region }

variable "region"       { default = "us-east-1" }
variable "cluster_name" { default = "cache-eks" }
```

### `infra/vpc.tf`
```hcl
module "vpc" {
  source  = "terraform-aws-modules/vpc/aws"
  version = "~> 5.8"

  name = "${var.cluster_name}-vpc"
  cidr = "10.0.0.0/16"

  azs             = ["${var.region}a", "${var.region}b"]
  private_subnets = ["10.0.1.0/24", "10.0.2.0/24"]
  public_subnets  = ["10.0.101.0/24", "10.0.102.0/24"]

  enable_nat_gateway   = true
  single_nat_gateway   = true   # save cost
  enable_dns_hostnames = true

  public_subnet_tags  = { "kubernetes.io/role/elb"          = 1 }
  private_subnet_tags = { "kubernetes.io/role/internal-elb" = 1 }
}
```

### `infra/eks.tf`
```hcl
module "eks" {
  source  = "terraform-aws-modules/eks/aws"
  version = "~> 20.20"

  cluster_name    = var.cluster_name
  cluster_version = "1.30"

  cluster_endpoint_public_access = true

  vpc_id     = module.vpc.vpc_id
  subnet_ids = module.vpc.private_subnets

  eks_managed_node_groups = {
    default = {
      instance_types = ["t3.small"]   # cheap; bump to t3.medium if needed
      min_size       = 1
      max_size       = 3
      desired_size   = 2
      capacity_type  = "SPOT"         # ~70% cheaper
    }
  }

  enable_irsa = true
}

output "cluster_name"     { value = module.eks.cluster_name }
output "cluster_endpoint" { value = module.eks.cluster_endpoint }
```

Deploy:
```powershell
# One-time: state bucket
aws s3api create-bucket --bucket cache-tfstate-REPLACEME --region us-east-1
aws s3api put-bucket-versioning --bucket cache-tfstate-REPLACEME --versioning-configuration Status=Enabled

cd infra
terraform init
terraform plan -out tfplan
terraform apply tfplan
```

Connect kubectl:
```powershell
aws eks update-kubeconfig --name $env:CLUSTER_NAME --region $env:AWS_REGION
kubectl get nodes
```

---

## 3. Kubernetes Manifests

Create `k8s/` with:

### `k8s/namespace.yaml`
```yaml
apiVersion: v1
kind: Namespace
metadata: { name: cache }
```

### `k8s/deployment.yaml`
```yaml
apiVersion: apps/v1
kind: Deployment
metadata: { name: cache, namespace: cache }
spec:
  replicas: 2
  selector: { matchLabels: { app: cache } }
  template:
    metadata: { labels: { app: cache } }
    spec:
      containers:
        - name: cache
          image: IMAGE_PLACEHOLDER        # patched by CI
          ports: [{ containerPort: 6379 }]
          resources:
            requests: { cpu: "100m", memory: "256Mi" }
            limits:   { cpu: "500m", memory: "512Mi" }
          readinessProbe:
            tcpSocket: { port: 6379 }
            initialDelaySeconds: 5
          livenessProbe:
            tcpSocket: { port: 6379 }
            initialDelaySeconds: 15
          securityContext:
            runAsNonRoot: true
            runAsUser: 10001
            readOnlyRootFilesystem: true
            allowPrivilegeEscalation: false
            capabilities: { drop: ["ALL"] }
```

### `k8s/service.yaml`
```yaml
apiVersion: v1
kind: Service
metadata:
  name: cache
  namespace: cache
  annotations:
    service.beta.kubernetes.io/aws-load-balancer-type: "nlb"
    service.beta.kubernetes.io/aws-load-balancer-scheme: "internet-facing"
spec:
  type: LoadBalancer
  selector: { app: cache }
  ports:
    - name: resp
      port: 6379
      targetPort: 6379
      protocol: TCP
```

### `k8s/hpa.yaml`
```yaml
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata: { name: cache, namespace: cache }
spec:
  scaleTargetRef: { apiVersion: apps/v1, kind: Deployment, name: cache }
  minReplicas: 2
  maxReplicas: 6
  metrics:
    - type: Resource
      resource: { name: cpu, target: { type: Utilization, averageUtilization: 70 } }
```

Apply manually once to verify:
```powershell
kubectl apply -f k8s/namespace.yaml
(Get-Content k8s/deployment.yaml) -replace 'IMAGE_PLACEHOLDER', "${env:ECR_REPO}:v0.0.1" | kubectl apply -f -
kubectl apply -f k8s/service.yaml
kubectl apply -f k8s/hpa.yaml
kubectl get svc -n cache   # grab EXTERNAL-IP
```

---

## 4. CI/CD — GitHub Actions with OIDC (no long-lived keys)

### 4a. One-time: create an IAM OIDC provider + role for GitHub

```powershell
# OIDC provider
aws iam create-open-id-connect-provider `
  --url https://token.actions.githubusercontent.com `
  --client-id-list sts.amazonaws.com `
  --thumbprint-list 6938fd4d98bab03faadb97b34396831e3780aea1
```

Create trust policy `trust.json` (replace `OWNER/REPO`):
```json
{
  "Version": "2012-10-17",
  "Statement": [{
    "Effect": "Allow",
    "Principal": { "Federated": "arn:aws:iam::ACCOUNT_ID:oidc-provider/token.actions.githubusercontent.com" },
    "Action": "sts:AssumeRoleWithWebIdentity",
    "Condition": {
      "StringEquals": { "token.actions.githubusercontent.com:aud": "sts.amazonaws.com" },
      "StringLike":   { "token.actions.githubusercontent.com:sub": "repo:OWNER/REPO:*" }
    }
  }]
}
```
```powershell
aws iam create-role --role-name GhaDeployer --assume-role-policy-document file://trust.json
aws iam attach-role-policy --role-name GhaDeployer --policy-arn arn:aws:iam::aws:policy/AmazonEC2ContainerRegistryPowerUser
aws iam attach-role-policy --role-name GhaDeployer --policy-arn arn:aws:iam::aws:policy/AmazonEKSClusterPolicy
# Plus an inline policy allowing eks:DescribeCluster on your cluster
```

Grant that role access to the cluster:
```powershell
eksctl create iamidentitymapping `
  --cluster $env:CLUSTER_NAME --region $env:AWS_REGION `
  --arn arn:aws:iam::$env:AWS_ACCOUNT:role/GhaDeployer `
  --group system:masters --username gha-deployer
```

Add two GitHub repo secrets:
- `AWS_ROLE_ARN` = `arn:aws:iam::<acct>:role/GhaDeployer`
- `AWS_REGION`   = `us-east-1`

### 4b. Workflow — `.github/workflows/ci-cd.yml`

```yaml
name: ci-cd
on:
  push:
    branches: [main]
  pull_request:
    branches: [main]

permissions:
  id-token: write
  contents: read
  security-events: write

env:
  AWS_REGION: ${{ secrets.AWS_REGION }}
  CLUSTER:    cache-eks
  APP:        cache

jobs:
  build-test:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21', cache: maven }
      - run: mvn -B -q verify
      - name: SpotBugs / static analysis
        run: mvn -B -q com.github.spotbugs:spotbugs-maven-plugin:check || true
      - uses: actions/upload-artifact@v4
        with: { name: jar, path: target/*.jar }

  docker-scan-push:
    needs: build-test
    if: github.ref == 'refs/heads/main'
    runs-on: ubuntu-latest
    outputs:
      image_tag: ${{ steps.meta.outputs.tag }}
    steps:
      - uses: actions/checkout@v4
      - uses: aws-actions/configure-aws-credentials@v4
        with:
          role-to-assume: ${{ secrets.AWS_ROLE_ARN }}
          aws-region:     ${{ env.AWS_REGION }}
      - uses: aws-actions/amazon-ecr-login@v2
        id: ecr

      - id: meta
        run: echo "tag=$(git rev-parse --short HEAD)" >> $GITHUB_OUTPUT

      - uses: docker/setup-buildx-action@v3
      - uses: docker/build-push-action@v6
        with:
          context: .
          push: true
          tags: ${{ steps.ecr.outputs.registry }}/${{ env.APP }}:${{ steps.meta.outputs.tag }}
          cache-from: type=gha
          cache-to:   type=gha,mode=max

      - name: Trivy image scan
        uses: aquasecurity/trivy-action@0.24.0
        with:
          image-ref: ${{ steps.ecr.outputs.registry }}/${{ env.APP }}:${{ steps.meta.outputs.tag }}
          format: sarif
          output: trivy.sarif
          severity: CRITICAL,HIGH
          exit-code: '1'
          ignore-unfixed: true
      - uses: github/codeql-action/upload-sarif@v3
        if: always()
        with: { sarif_file: trivy.sarif }

  deploy:
    needs: docker-scan-push
    runs-on: ubuntu-latest
    environment: production
    steps:
      - uses: actions/checkout@v4
      - uses: aws-actions/configure-aws-credentials@v4
        with:
          role-to-assume: ${{ secrets.AWS_ROLE_ARN }}
          aws-region:     ${{ env.AWS_REGION }}
      - name: kubeconfig
        run: aws eks update-kubeconfig --name $CLUSTER --region $AWS_REGION
      - name: Deploy
        env:
          IMG: ${{ needs.docker-scan-push.outputs.image_tag }}
          REG: ${{ secrets.AWS_ACCOUNT }}.dkr.ecr.${{ env.AWS_REGION }}.amazonaws.com
        run: |
          kubectl apply -f k8s/namespace.yaml
          sed "s|IMAGE_PLACEHOLDER|$REG/$APP:$IMG|g" k8s/deployment.yaml | kubectl apply -f -
          kubectl apply -f k8s/service.yaml
          kubectl apply -f k8s/hpa.yaml
          kubectl rollout status deploy/cache -n cache --timeout=180s
```

Add `AWS_ACCOUNT` as a repo secret (plain account ID).

---

## 5. Observability

Install the metrics server (required for HPA):
```powershell
kubectl apply -f https://github.com/kubernetes-sigs/metrics-server/releases/latest/download/components.yaml
```

### Prometheus + Grafana (kube-prometheus-stack)
```powershell
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
helm repo update
helm install monitoring prometheus-community/kube-prometheus-stack `
  --namespace monitoring --create-namespace `
  --set grafana.adminPassword=changeme
kubectl -n monitoring port-forward svc/monitoring-grafana 3000:80
# open http://localhost:3000  (admin / changeme)
```

### Logs → CloudWatch
```powershell
aws eks create-addon --cluster-name $env:CLUSTER_NAME --addon-name amazon-cloudwatch-observability
```

---

## 6. Security Hardening

- **Secrets:** use AWS Secrets Manager + `external-secrets` operator; never bake secrets into images.
- **Network policies:** install Calico and deny-all by default, allow only ingress to port 6379 from the LB.
- **Image signing:** add `cosign sign` step after push; verify with `policy-controller`.
- **SBOM:** `syft packages . -o cyclonedx-json > sbom.json` as a workflow artifact.
- **Dependabot:** enable in `.github/dependabot.yml` for Maven + GitHub Actions.
- **Branch protection:** require `ci-cd / build-test` and `docker-scan-push` to pass before merge.

---

## 7. Cost Control (important for 200 credits)

| Resource                      | ~Cost / month   |
|-------------------------------|------------------|
| EKS control plane             | $73              |
| 2× t3.small SPOT              | ~$9              |
| NAT Gateway (single-AZ)       | ~$32             |
| NLB                           | ~$16             |
| ECR storage (< 1 GB)          | ~$0.10           |
| **Total**                     | **~$130/mo**     |

Tips:
- `terraform destroy` whenever you're not demoing.
- Set a Budget alert: `aws budgets create-budget` at $50 / month with SNS email action.
- Use **Fargate profiles** for EKS instead of EC2 nodes if traffic is sporadic.

---

## 8. Cheaper Alternatives

### A. **ECS Fargate** (~$15/mo for one task, no control-plane fee)
Replace sections 2 & 3 with:
- `aws ecs create-cluster --cluster-name cache`
- A task definition pointing at the ECR image, port 6379
- A Fargate service behind an NLB
- GitHub Actions step: `aws ecs update-service --force-new-deployment`

### B. **AWS App Runner** (simplest — ~$5-10/mo idle)
Not ideal because App Runner expects HTTP, not raw TCP/RESP. Skip for this repo.

### C. **Single EC2 t3.micro + docker-compose** (free tier for 12 months)
```powershell
aws ec2 run-instances --image-id ami-xxxx --instance-type t3.micro ...
# ssh in, install docker, docker compose up -d
```
Cheapest for a demo; no autoscaling, no rolling updates.

---

## 9. Verify the Deployment

```powershell
$LB = kubectl get svc cache -n cache -o jsonpath='{.status.loadBalancer.ingress[0].hostname}'
# install redis-cli locally
redis-cli -h $LB -p 6379 PING     # expect: PONG
redis-cli -h $LB -p 6379 SET k v
redis-cli -h $LB -p 6379 GET k
```

---

## 10. Tear-down

```powershell
kubectl delete ns cache monitoring
cd infra; terraform destroy
aws ecr delete-repository --repository-name cache --force
aws iam delete-role --role-name GhaDeployer
```

---

## Reference checklist

- [ ] AWS CLI configured, account ID known
- [ ] ECR repo created, lifecycle policy set
- [ ] Terraform state bucket created
- [ ] `terraform apply` succeeded
- [ ] `kubectl get nodes` returns Ready
- [ ] OIDC provider + `GhaDeployer` role exist
- [ ] GitHub secrets `AWS_ROLE_ARN`, `AWS_REGION`, `AWS_ACCOUNT` set
- [ ] Workflow green on main
- [ ] `redis-cli PING` against the NLB returns `PONG`
- [ ] Budget alert configured
- [ ] Monitoring stack installed
