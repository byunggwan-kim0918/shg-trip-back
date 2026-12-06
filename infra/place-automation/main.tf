terraform {
  required_version = ">= 1.10"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.100.0"
    }
  }
  backend "s3" {}
}

variable "aws_region" {
  type    = string
  default = "ap-northeast-2"
  validation {
    condition     = var.aws_region == "ap-northeast-2"
    error_message = "서울 운영 계정의 장소 전용 상태를 사용합니다."
  }
}

provider "aws" {
  region              = var.aws_region
  allowed_account_ids = ["136497099467"]
}

variable "existing" {
  type = object({
    private_subnets = set(string)
    security_group  = string
  })
  validation {
    condition     = length(var.existing.private_subnets) > 0 && alltrue([for id in var.existing.private_subnets : can(regex("^subnet-[a-f0-9]+$", id))]) && can(regex("^sg-[a-f0-9]+$", var.existing.security_group))
    error_message = "기존 프라이빗 서브넷과 승인된 태스크 보안 그룹이 필요합니다."
  }
}

locals {
  data_bucket     = "shgtrip-data-136497099467"
  data_bucket_arn = "arn:aws:s3:::${local.data_bucket}"
  cluster_name    = "shgtrip-cluster"
  cluster_arn     = "arn:aws:ecs:ap-northeast-2:136497099467:cluster/${local.cluster_name}"
  batch_ecr_arn   = "arn:aws:ecr:ap-northeast-2:136497099467:repository/shgtrip-batch"
  alert_arn       = "arn:aws:sns:ap-northeast-2:136497099467:shgtrip-pipeline-alerts"
  task_arn        = "arn:aws:ecs:ap-northeast-2:136497099467:task/${local.cluster_name}/*"
  sync_rule_arn   = "arn:aws:events:ap-northeast-2:136497099467:rule/StepFunctionsGetEventsForECSTaskRule"
  countries       = "${path.module}/../../place-pipeline/countries"
}
