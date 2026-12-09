terraform{
    required_version = ">=1.6"
    required_providers {
        aws = {
            source  = "hashicorp/aws",
            version = ">= 5.60"
        }
    }
    backend "s3" {
        bucket = "cache-tfstate-REPLACEME"
        key = "eks/terraform.tfstate"
        region = "us-east-1"
    }
}

provider "aws" { region = var.region }
variable "region" { default = "us-east-1" }
variable "cluster_name" { default = "cache-eks"}
