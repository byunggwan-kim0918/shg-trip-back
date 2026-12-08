variable "routing_refresh_repository_enabled" {
  description = "갱신 이미지를 게시할 저장소를 스케줄러 구성 전에 준비한다."
  type        = bool
  default     = false
}

variable "routing_scheduler" {
  description = "승인된 갱신 이미지와 TAGO 비밀 참조. 기본값이면 AWS 갱신 리소스를 구성하지 않는다."
  type = object({
    image                = string
    tago_secret_arn      = string
    scopes               = optional(set(string), ["kr-tago-rail", "kr-tago-express", "kr-tago-intercity", "jp-hiroshima-hiroden-bus"])
    enabled              = optional(bool, false)
    github_cron_disabled = optional(bool, false)
    canary_at            = optional(string)
  })
  default = null
  validation {
    condition = var.routing_scheduler == null ? true : (
      can(regex("^[0-9]{12}\\.dkr\\.ecr\\.ap-northeast-2\\.amazonaws\\.com/[a-z0-9-]+@sha256:[a-f0-9]{64}$", var.routing_scheduler.image)) &&
      can(regex("^arn:aws:secretsmanager:ap-northeast-2:[0-9]{12}:secret:shgtrip/transport-tago-[A-Za-z0-9]{6}$", var.routing_scheduler.tago_secret_arn)) &&
      length(var.routing_scheduler.scopes) > 0 &&
      alltrue([for scope in var.routing_scheduler.scopes : can(regex("^[a-z0-9]+(-[a-z0-9]+)*$", scope))]) &&
      (var.routing_scheduler.canary_at == null
        ? (!var.routing_scheduler.enabled || var.routing_scheduler.github_cron_disabled)
        : can(regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T([01][0-9]|2[0-3]):[0-5][0-9]:00$", var.routing_scheduler.canary_at))
      )
    )
    error_message = "고정 이미지와 TAGO 키 참조가 필요합니다. 반복 예약에는 GitHub 예약 중지가 필요합니다."
  }
}

locals {
  routing_scheduler_name = "${var.project}-direct-refresh"
  routing_scheduler_targets = {
    worker = {
      service = "ecs-tasks"
      source  = "arn:aws:ecs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:*"
    }
    task = {
      service = "states"
      source  = "arn:aws:states:${var.aws_region}:${data.aws_caller_identity.current.account_id}:stateMachine:${local.routing_scheduler_name}"
    }
    clock = {
      service = "scheduler"
      source  = "arn:aws:scheduler:${var.aws_region}:${data.aws_caller_identity.current.account_id}:schedule-group/${local.routing_scheduler_name}"
    }
  }
  routing_scheduler_roles    = var.routing_scheduler == null ? {} : local.routing_scheduler_targets
  routing_execution_arn      = "${local.routing_direct_arn}/execution/*"
  routing_scheduler_scopes   = var.routing_scheduler == null ? toset([]) : var.routing_scheduler.scopes
  routing_scheduler_pointers = [for scope in local.routing_scheduler_scopes : "${local.routing_direct_arn}/${scope}/current.json"]
  routing_scheduler_bundles  = [for scope in local.routing_scheduler_scopes : "${local.routing_direct_arn}/${scope}/bundles/*.json"]
  routing_scheduler_catalogs = [for scope in local.routing_scheduler_scopes : "${local.routing_direct_arn}/catalog/${scope}.json"]
}

# 공용 앱·배치 ECR의 최근 10개 자동 삭제에서 현재판·복구판을 보호한다.
resource "aws_ecr_repository" "routing_refresh" {
  count                = var.routing_refresh_repository_enabled || var.routing_scheduler != null ? 1 : 0
  name                 = local.routing_scheduler_name
  image_tag_mutability = "IMMUTABLE"

  image_scanning_configuration {
    scan_on_push = true
  }

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_ecr_lifecycle_policy" "routing_refresh" {
  count      = length(aws_ecr_repository.routing_refresh)
  repository = aws_ecr_repository.routing_refresh[0].name
  policy = jsonencode({ rules = [{
    rulePriority = 1
    description  = "태그 없는 이미지만 일주일 이후 삭제"
    selection = {
      tagStatus   = "untagged"
      countType   = "sinceImagePushed"
      countUnit   = "days"
      countNumber = 7
    }
    action = { type = "expire" }
  }] })
}

resource "aws_iam_role" "routing_scheduler" {
  for_each = local.routing_scheduler_roles
  name     = "${local.routing_scheduler_name}-${each.key}"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "${each.value.service}.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = {
        StringEquals = { "aws:SourceAccount" = data.aws_caller_identity.current.account_id }
        ArnLike      = { "aws:SourceArn" = each.value.source }
      }
    }]
  })
}

resource "aws_iam_role_policy" "routing_scheduler_worker" {
  count = var.routing_scheduler == null ? 0 : 1
  name  = "publish-approved-snapshots"
  role  = aws_iam_role.routing_scheduler["worker"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = "secretsmanager:GetSecretValue", Resource = var.routing_scheduler.tago_secret_arn },
      { Effect = "Allow", Action = "s3:GetObject",
        Resource = concat(local.routing_scheduler_catalogs, local.routing_direct_gtfs,
      local.routing_scheduler_pointers, local.routing_scheduler_bundles, [local.routing_execution_arn]) },
      { Effect   = "Allow", Action = "s3:PutObject",
        Resource = concat(local.routing_scheduler_bundles, [local.routing_execution_arn]),
      Condition = { StringEquals = { "s3:if-none-match" = "*" } } },
      { Effect   = "Allow", Action = "s3:PutObject",
        Resource = concat(local.routing_scheduler_pointers, [local.routing_execution_arn]),
      Condition = { Null = { "s3:if-match" = "false" } } }
    ]
  })
}

resource "aws_ecs_task_definition" "routing_scheduler" {
  count                    = var.routing_scheduler == null ? 0 : 1
  family                   = local.routing_scheduler_name
  cpu                      = "256"
  memory                   = "512"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  execution_role_arn       = aws_iam_role.ecs_execution.arn
  task_role_arn            = aws_iam_role.routing_scheduler["worker"].arn
  lifecycle {
    precondition {
      condition     = startswith(var.routing_scheduler.image, "${aws_ecr_repository.routing_refresh[0].repository_url}@")
      error_message = "갱신 작업은 복구판 보관을 보장하는 전용 ECR 이미지로만 실행할 수 있습니다."
    }
  }
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }
  container_definitions = jsonencode([{
    name      = "refresh"
    image     = var.routing_scheduler.image
    user      = "10001"
    essential = true
    environment = [
      { name = "BUCKET", value = aws_s3_bucket.data.bucket },
      { name = "SCOPES", value = join(",", sort(tolist(local.routing_scheduler_scopes))) },
      { name = "TAGO_SECRET_ARN", value = var.routing_scheduler.tago_secret_arn }
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.batch.name
        awslogs-region        = var.aws_region
        awslogs-stream-prefix = "routing-refresh"
      }
    }
  }])
}

resource "aws_iam_role_policy" "routing_scheduler_task" {
  count = var.routing_scheduler == null ? 0 : 1
  name  = "run-refresh-and-report-failure"
  role  = aws_iam_role.routing_scheduler["task"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Effect = "Allow", Action = "ecs:RunTask", Resource = aws_ecs_task_definition.routing_scheduler[0].arn,
      Condition = { ArnEquals = { "ecs:cluster" = aws_ecs_cluster.main.arn } } },
      { Effect = "Allow", Action = "ecs:DescribeTasks",
      Resource = "arn:aws:ecs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:task/${aws_ecs_cluster.main.name}/*" },
      { Effect   = "Allow", Action = "ecs:StopTask",
        Resource = "arn:aws:ecs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:task/${aws_ecs_cluster.main.name}/*",
      Condition = { StringEquals = { "aws:ResourceTag/RoutingRefresh" = "true" } } },
      { Effect   = "Allow", Action = "ecs:TagResource",
        Resource = "arn:aws:ecs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:task/${aws_ecs_cluster.main.name}/*",
      Condition = { StringEquals = { "ecs:CreateAction" = "RunTask" } } },
      { Effect   = "Allow", Action = "iam:PassRole",
        Resource = [aws_iam_role.ecs_execution.arn, aws_iam_role.routing_scheduler["worker"].arn],
      Condition = { StringEquals = { "iam:PassedToService" = "ecs-tasks.amazonaws.com" } } },
      { Effect = "Allow", Action = ["events:PutTargets", "events:PutRule", "events:DescribeRule"],
      Resource = "arn:aws:events:${var.aws_region}:${data.aws_caller_identity.current.account_id}:rule/StepFunctionsGetEventsForECSTaskRule" },
      { Effect = "Allow", Action = "sns:Publish", Resource = aws_sns_topic.pipeline_alerts.arn }
    ]
  })
}

resource "aws_sfn_state_machine" "routing_scheduler" {
  count      = var.routing_scheduler == null ? 0 : 1
  name       = local.routing_scheduler_name
  role_arn   = aws_iam_role.routing_scheduler["task"].arn
  depends_on = [aws_iam_role_policy.routing_scheduler_task, aws_iam_role_policy.routing_scheduler_worker]
  definition = jsonencode({
    StartAt = "Refresh"
    States = {
      Refresh = {
        Type           = "Task"
        Resource       = "arn:aws:states:::ecs:runTask.sync"
        TimeoutSeconds = 540
        Parameters = {
          Cluster         = aws_ecs_cluster.main.arn
          TaskDefinition  = aws_ecs_task_definition.routing_scheduler[0].arn
          LaunchType      = "FARGATE"
          "ClientToken.$" = "States.Hash($.scheduledTime, 'SHA-256')"
          Tags            = [{ Key = "RoutingRefresh", Value = "true" }]
          NetworkConfiguration = { AwsvpcConfiguration = {
            AssignPublicIp = "DISABLED"
            SecurityGroups = [aws_security_group.app.id]
            Subnets        = [aws_subnet.private_2a.id]
          } }
          Overrides = { ContainerOverrides = [{
            Name        = "refresh"
            "Command.$" = "States.Array($.scheduledTime, $.canaryAt)"
          }] }
        }
        Retry = [{ ErrorEquals = ["ECS.AmazonECSException", "AmazonECS.Unknown"], IntervalSeconds = 20, MaxAttempts = 1 }]
        Catch = [{ ErrorEquals = ["States.ALL"], Next = "NotifyFailure" }]
        End   = true
      }
      NotifyFailure = {
        Type     = "Task"
        Resource = "arn:aws:states:::sns:publish"
        Parameters = {
          TopicArn = aws_sns_topic.pipeline_alerts.arn
          Subject  = "[shgtrip] 교통 시간표 자동 갱신 실패"
          Message  = "직통 갱신 실행 기록과 공급자별 게시·만료 상태를 확인하세요."
        }
        Next = "Failed"
      }
      Failed = { Type = "Fail" }
    }
  })
}

resource "aws_iam_role_policy" "routing_scheduler_clock" {
  count = var.routing_scheduler == null ? 0 : 1
  name  = "invoke-approved-refresh"
  role  = aws_iam_role.routing_scheduler["clock"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = "states:StartExecution",
    Resource = aws_sfn_state_machine.routing_scheduler[0].arn }]
  })
}

resource "aws_scheduler_schedule_group" "routing_direct" {
  count = var.routing_scheduler == null ? 0 : 1
  name  = local.routing_scheduler_name
}

resource "aws_scheduler_schedule" "routing_direct" {
  count                        = var.routing_scheduler == null ? 0 : 1
  name                         = local.routing_scheduler_name
  group_name                   = aws_scheduler_schedule_group.routing_direct[0].name
  state                        = var.routing_scheduler.enabled ? "ENABLED" : "DISABLED"
  schedule_expression          = var.routing_scheduler.canary_at == null ? "cron(23 0,6,12,18 * * ? *)" : "at(${var.routing_scheduler.canary_at})"
  schedule_expression_timezone = "Asia/Seoul"
  depends_on                   = [aws_iam_role_policy.routing_scheduler_clock]
  lifecycle {
    precondition {
      condition = var.routing_scheduler.canary_at == null ? true : try(
        (tonumber(substr(var.routing_scheduler.canary_at, 11, 2)) % 6) * 60 + tonumber(substr(var.routing_scheduler.canary_at, 14, 2)) > 53,
        false
        ) && try(
        (tonumber(substr(var.routing_scheduler.canary_at, 11, 2)) % 6) * 60 + tonumber(substr(var.routing_scheduler.canary_at, 14, 2)) < 353,
        false
      )
      error_message = "단발 검증은 기존 GitHub 예약과 최소 30분 이상 떨어진 시각에만 실행합니다."
    }
    precondition {
      condition     = var.routing_direct_aws_enabled && length(setsubtract(local.routing_scheduler_scopes, var.routing_direct_scopes)) == 0
      error_message = "승인된 공급자에만 자동 갱신을 연결할 수 있습니다."
    }
  }
  flexible_time_window {
    mode = "OFF"
  }
  target {
    arn      = aws_sfn_state_machine.routing_scheduler[0].arn
    role_arn = aws_iam_role.routing_scheduler["clock"].arn
    # 예약 시각 표시의 꺾쇠가 JSON에서 이스케이프되면 Scheduler가 이를 실제 시간으로 바꾸지 못한다.
    input = replace(jsonencode({
      scheduledTime = "<aws.scheduler.scheduled-time>"
      canaryAt      = var.routing_scheduler.canary_at == null ? "-" : "${var.routing_scheduler.canary_at}+09:00"
    }), "\\u003caws.scheduler.scheduled-time\\u003e", "<aws.scheduler.scheduled-time>")
    retry_policy {
      maximum_retry_attempts       = 1
      maximum_event_age_in_seconds = 900
    }
  }
}

resource "aws_cloudwatch_metric_alarm" "routing_schedule_missing" {
  count               = try(var.routing_scheduler.enabled && var.routing_scheduler.canary_at == null, false) ? 1 : 0
  alarm_name          = "${local.routing_scheduler_name}-missing-success"
  namespace           = "AWS/States"
  metric_name         = "ExecutionsSucceeded"
  dimensions          = { StateMachineArn = aws_sfn_state_machine.routing_scheduler[0].arn }
  statistic           = "Sum"
  period              = 21600
  evaluation_periods  = 2
  datapoints_to_alarm = 2
  threshold           = 1
  comparison_operator = "LessThanThreshold"
  treat_missing_data  = "breaching"
  alarm_actions       = [aws_sns_topic.pipeline_alerts.arn]
}

resource "aws_cloudwatch_metric_alarm" "routing_schedule_delivery" {
  count               = var.routing_scheduler == null ? 0 : 1
  alarm_name          = "${local.routing_scheduler_name}-delivery-dropped"
  alarm_description   = "예약 대상 호출이 재시도 후에도 실패"
  namespace           = "AWS/Scheduler"
  metric_name         = "InvocationDroppedCount"
  dimensions          = { ScheduleGroup = aws_scheduler_schedule_group.routing_direct[0].name }
  statistic           = "Sum"
  period              = 60
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.pipeline_alerts.arn]
}
