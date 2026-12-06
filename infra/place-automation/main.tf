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

variable "country_resources" {
  description = "국가별 보고와 전환 사양. 원천 구축은 source_jobs의 별도 사양을 사용한다."
  type = map(object({
    cpu    = number
    memory = number
    disk   = optional(number, 20)
  }))
  default = {}
  validation {
    condition = alltrue([for code, r in var.country_resources :
      can(regex("^[A-Z]{2}$", code)) && contains([1024, 2048, 4096], r.cpu) &&
      r.memory >= 2 * r.cpu && r.memory <= min(8 * r.cpu, 30720) && r.memory % 1024 == 0 &&
      r.disk >= 20 && r.disk <= 200 && floor(r.disk) == r.disk
    ])
    error_message = "국가 코드, Fargate CPU·메모리 조합과 20~200GiB 디스크를 확인하십시오."
  }
}
