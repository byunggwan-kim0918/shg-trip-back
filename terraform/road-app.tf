locals {
  road_versions   = jsondecode(file("${path.module}/road-versions.json"))
  road_containers = jsondecode(file("${path.module}/road-containers.json"))
  road_app_env    = { for item in one([for c in local.road_containers : c if c.name == "app"]).environment : item.name => item.value }
  road_direct_runtime = {
    ROUTING_DIRECT_ENABLED         = "true"
    ROUTING_DIRECT_INDEX_URI       = "s3://${aws_s3_bucket.data.bucket}/routing/direct/kr-tago-land/current.json"
    ROUTING_DIRECT_COVERAGE_AREAS  = "KR"
    ROUTING_DIRECT_COMMERCIAL_USE  = "true"
    ROUTING_DIRECT_REFRESH_ENABLED = "true"
    ROUTING_DIRECT_REFRESH_BUCKET  = aws_s3_bucket.data.bucket
  }

  # :34는 직통 시간표를 켜기 전의 복구판이고, 배포 검사는 실제 운영 환경을 road-containers.json에서 읽는다.
  road_live_routing_env = concat(keys(local.road_direct_runtime), ["SPRING_APPLICATION_JSON"])
  road_import_containers = [
    for container in local.road_containers : merge(container, {
      environment = [for item in container.environment : item if
      container.name != "app" || !contains(local.road_live_routing_env, item.name)]
    })
  ]
}
resource "aws_iam_role_policy" "road_read" {
  name = "shgtrip-road-fixed-versions"
  role = aws_iam_role.app_task.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [for key, version in local.road_versions : {
      Effect    = "Allow"
      Action    = "s3:GetObjectVersion"
      Resource  = "${aws_s3_bucket.data.arn}/${local.road_prefix}${key}"
      Condition = { StringEquals = { "s3:VersionId" = version, "aws:SourceVpce" = aws_vpc_endpoint.road_s3.id } }
    }]
  })
}
removed {
  from = aws_ecs_task_definition.road_app

  lifecycle {
    destroy = false
  }
}

import {
  to = aws_ecs_task_definition.road_national
  id = "arn:aws:ecs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:task-definition/shgtrip-app:34"
}

resource "aws_ecs_task_definition" "road_national" {
  family                   = "shgtrip-app"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "1024"
  memory                   = "3072"
  execution_role_arn       = aws_iam_role.ecs_execution.arn
  task_role_arn            = aws_iam_role.app_task.arn
  skip_destroy             = true
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }
  # 생략하면 Fargate 기본 20GiB 임시 저장소를 사용한다.
  volume { name = "road" }
  container_definitions = jsonencode(local.road_import_containers)
  depends_on            = [aws_iam_role_policy.road_read]
  lifecycle {
    prevent_destroy = true

    precondition {
      condition = (
        length(setsubtract(["KR", "JP"], split(",", local.road_app_env.ROUTING_VALHALLA_COVERAGE_AREAS))) == 0 &&
        length(setsubtract(["CAR", "WALK"], split(",", local.road_app_env.ROUTING_VALHALLA_MODES))) == 0 &&
        local.road_app_env.ROUTING_VALHALLA_TYPE == "valhalla-cli" &&
        local.road_app_env.ROUTING_ROAD_ENABLED == "true"
      )
      error_message = "운영 도로 설정에는 한국·일본과 자동차·도보가 필요합니다."
    }

    precondition {
      condition = alltrue([
        for name, value in local.road_direct_runtime : lookup(local.road_app_env, name, null) == value
      ])
      error_message = "직통 시간표를 켠 후에는 Git의 배포 검사 기준과 운영 앱 설정이 일치해야 합니다."
    }

    precondition {
      condition     = length(local.road_versions) == 5 && alltrue([for key in local.road_files : length(local.road_versions[key]) >= 20])
      error_message = "승인된 그래프 5개 버전 필수"
    }
  }
  tags = {}
}
