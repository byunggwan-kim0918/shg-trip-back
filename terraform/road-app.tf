locals {
  road_versions   = jsondecode(file("${path.module}/road-versions.json"))
  road_containers = jsondecode(file("${path.module}/road-containers.json"))
  road_app_env    = { for item in one([for c in local.road_containers : c if c.name == "app"]).environment : item.name => item.value }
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
resource "aws_ecs_task_definition" "road_app" {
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
  container_definitions = jsonencode(local.road_containers)
  depends_on            = [aws_iam_role_policy.road_read]
  lifecycle {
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
      condition     = length(local.road_versions) == 5 && alltrue([for key in local.road_files : length(local.road_versions[key]) >= 20])
      error_message = "승인된 그래프 5개 버전 필수"
    }
  }
  tags = { Project = var.project, Env = var.env }
}
