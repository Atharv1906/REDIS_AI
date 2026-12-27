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
- Session Manager plugin — `session-manager-plugin --version`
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

Terraform creates the encrypted ECR repository and a lifecycle policy that keeps the last 10 images.

Test push locally:
```powershell
aws ecr get-login-password --region $env:AWS_REGION | docker login --username AWS --password-stdin $env:ECR_REPO
docker build -t ${env:APP_NAME}:local .
docker tag  ${env:APP_NAME}:local ${env:ECR_REPO}:v0.0.1
docker push ${env:ECR_REPO}:v0.0.1
```

---

## 2. Infrastructure with Terraform

The checked-in `infra/` Terraform files create the VPC, EKS cluster, ECR repository, GitHub OIDC provider, and deploy role. The remote state bucket is encrypted, versioned, and private.

Deploy:
```powershell
cd infra
terraform init
terraform plan -out tfplan
terraform apply tfplan
$env:AWS_REGION = "us-east-1"
$env:CLUSTER_NAME = terraform output -raw cluster_name
$env:AWS_ACCOUNT = (aws sts get-caller-identity --query Account --output text)
$env:ECR_REPO = terraform output -raw ecr_repository_url
$env:AWS_ROLE_ARN = terraform output -raw github_actions_role_arn
cd ..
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
kubectl get svc -n cache   # internal NLB hostname; reachable only inside the VPC
```

The service is intentionally private. To connect from your computer, use the
SSM port-forwarding instructions in [section 9](#9-verify-the-deployment).

---

## 4. CI/CD — GitHub Actions with OIDC (no long-lived keys)

Terraform creates the GitHub OIDC provider and a dedicated deployment role,
restricts trust to pushes from this repository's `main` branch, and grants the
role cluster-admin access through an EKS access entry. Add the Terraform output
`github_actions_role_arn` as the GitHub repository variable `AWS_ROLE_ARN`
(Settings → Secrets and variables → Actions → Variables).

### 4b. Workflow — `.github/workflows/deploy.yml`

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
      - uses: actions/setup-python@v5
        with: { python-version: '3.13', cache: pip, cache-dependency-path: requirements-dev.txt }
      - run: python -m pip install -r requirements-dev.txt
      - run: python -m unittest discover -s tests -v
      - uses: actions/upload-artifact@v4
        with: { name: test-results, path: tests }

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
- **Dependabot:** enable in `.github/dependabot.yml` for pip + GitHub Actions.
- **Branch protection:** require `ci-cd / build-test` and `docker-scan-push` to pass before merge.

---

## 7. Cost Control (important for 200 credits)

| Resource                      | ~Cost / month   |
|-------------------------------|------------------|
| EKS control plane             | $73              |
| 2× t3.small SPOT              | ~$9              |
| NAT Gateway (single-AZ)       | ~$32             |
| NLB                           | ~$16             |
| SSM tunnel host (t3.micro)    | ~$8               |
| ECR storage (< 1 GB)          | ~$0.10           |
| **Total**                     | **~$140/mo**     |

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
$env:SSM_INSTANCE_ID = terraform -chdir=infra output -raw ssm_tunnel_instance_id
$env:CACHE_HOST = kubectl get svc cache -n cache -o jsonpath='{.status.loadBalancer.ingress[0].hostname}'
aws ssm start-session `
  --target $env:SSM_INSTANCE_ID `
  --document-name AWS-StartPortForwardingSessionToRemoteHost `
  --parameters "{`"host`":[`"$env:CACHE_HOST`"],`"portNumber`":[`"6379`"],`"localPortNumber`":[`"6379`"]}"
# Keep the SSM session open in this terminal.
# install redis-cli locally
redis-cli -h 127.0.0.1 -p 6379 PING     # expect: PONG
redis-cli -h 127.0.0.1 -p 6379 SET k v
redis-cli -h 127.0.0.1 -p 6379 GET k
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
