data "aws_ssm_parameter" "amazon_linux_2023" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64"
}

resource "aws_iam_role" "ssm_tunnel" {
  name = "${var.cluster_name}-ssm-tunnel"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Principal = {
        Service = "ec2.amazonaws.com"
      }
      Action = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy_attachment" "ssm_tunnel" {
  role       = aws_iam_role.ssm_tunnel.name
  policy_arn = "arn:${data.aws_partition.current.partition}:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_instance_profile" "ssm_tunnel" {
  name = "${var.cluster_name}-ssm-tunnel"
  role = aws_iam_role.ssm_tunnel.name
}

resource "aws_security_group" "ssm_tunnel" {
  name_prefix = "${var.cluster_name}-ssm-tunnel-"
  description = "Egress-only SSM tunnel host for the private cache service"
  vpc_id      = module.vpc.vpc_id

  egress {
    from_port   = 443
    to_port     = 443
    protocol    = "tcp"
    cidr_blocks = ["0.0.0.0/0"]
  }

  egress {
    from_port   = 6379
    to_port     = 6379
    protocol    = "tcp"
    cidr_blocks = [var.vpc_cidr]
  }
}

resource "aws_instance" "ssm_tunnel" {
  ami                         = data.aws_ssm_parameter.amazon_linux_2023.value
  instance_type               = "t3.micro"
  subnet_id                   = module.vpc.private_subnets[0]
  vpc_security_group_ids      = [aws_security_group.ssm_tunnel.id]
  iam_instance_profile        = aws_iam_instance_profile.ssm_tunnel.name
  associate_public_ip_address = false

  metadata_options {
    http_tokens = "required"
  }

  root_block_device {
    encrypted   = true
    volume_type = "gp3"
    volume_size = 8
  }

  tags = {
    Name = "${var.cluster_name}-ssm-tunnel"
  }
}

resource "aws_vpc_security_group_ingress_rule" "ssm_tunnel_node_ports" {
  security_group_id            = module.eks.node_security_group_id
  referenced_security_group_id = aws_security_group.ssm_tunnel.id
  ip_protocol                  = "tcp"
  from_port                    = 30000
  to_port                      = 32767
  description                  = "Allow the SSM tunnel to reach Kubernetes service NodePorts"
}

resource "aws_vpc_security_group_ingress_rule" "internal_nlb_node_ports" {
  security_group_id = module.eks.node_security_group_id
  cidr_ipv4         = module.vpc.private_subnets_cidr_blocks[0]
  ip_protocol       = "tcp"
  from_port         = 30000
  to_port           = 32767
  description       = "Allow internal NLB health checks from private subnets"
}

output "ssm_tunnel_instance_id" {
  value = aws_instance.ssm_tunnel.id
}
