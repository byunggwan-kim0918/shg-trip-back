variable "source_jobs" {
  type = map(object({
    image     = string
    reader    = string
    spec_json = string
    schedule  = string
    timeout   = number
    size      = optional(string, "2vcpu")
  }))
  default = {}
  validation {
    condition = alltrue([for code, r in var.source_jobs :
      can(regex("^[A-Z]{2}$", code)) &&
      can(regex("^136497099467[.]dkr[.]ecr[.]ap-northeast-2[.]amazonaws[.]com/shgtrip-batch@sha256:[0-9a-f]{64}$", r.image)) &&
      can(regex("^arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/report-reader-${lower(code)}-[A-Za-z0-9]{6}$", r.reader)) &&
      try(jsondecode(r.spec_json).country == code && jsondecode(r.spec_json).timeout == r.timeout && jsondecode(r.spec_json).legacy_drained == true, false) &&
      contains(["2vcpu", "4vcpu"], r.size) && r.timeout >= 60 && r.timeout <= 14400 && floor(r.timeout) == r.timeout
    ])
    error_message = "승인 국가의 읽기 계정·이미지·원천 설정·실행 제한이 필요합니다."
  }
}
locals {
  source_roles = merge([for code, r in var.source_jobs : {
    for kind, service in { task = "ecs-tasks", execution = "ecs-tasks", workflow = "states", scheduler = "scheduler" } :
    "${code}-${kind}" => { code = code, service = service }
  }]...)
}
resource "aws_iam_role" "source" {
  for_each = local.source_roles
  name     = "shgtrip-source-${lower(each.key)}"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{
    Effect    = "Allow", Action = "sts:AssumeRole", Principal = { Service = "${each.value.service}.amazonaws.com" },
    Condition = { StringEquals = { "aws:SourceAccount" = "136497099467" } }
  }] })
}
resource "aws_cloudwatch_log_group" "source" {
  for_each          = var.source_jobs
  name              = "/ecs/shgtrip/place-source/${each.key}"
  retention_in_days = 14
}
resource "aws_iam_role_policy" "source_task" {
  for_each = var.source_jobs
  role     = aws_iam_role.source["${each.key}-task"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "s3:ListBucket", Resource = local.data_bucket_arn,
    Condition = { StringEquals = { "s3:prefix" = "phase6/source/${each.key}/control.json" } } },
    { Effect = "Allow", Action = "s3:GetObjectVersion", Resource = ["${local.data_bucket_arn}/phase6/source/${each.key}/inputs/*",
    "${local.data_bucket_arn}/phase6/source/${each.key}/cache/*"] },
    { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = [for key in ["control.json", "cache/*", "candidates/*"] :
    "${local.data_bucket_arn}/phase6/source/${each.key}/${key}"] }
  ] })
}
resource "aws_iam_role_policy" "source_execution" {
  for_each = var.source_jobs
  role     = aws_iam_role.source["${each.key}-execution"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "secretsmanager:GetSecretValue", Resource = each.value.reader },
    { Effect = "Allow", Action = "ecr:GetAuthorizationToken", Resource = "*" },
    { Effect = "Allow", Action = ["ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer", "ecr:BatchCheckLayerAvailability"], Resource = local.batch_ecr_arn },
    { Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "${aws_cloudwatch_log_group.source[each.key].arn}:*" }
  ] })
}
resource "aws_ecs_task_definition" "source" {
  for_each                 = var.source_jobs
  family                   = "shgtrip-source-${lower(each.key)}"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = each.value.size == "4vcpu" ? 4096 : 2048
  memory                   = each.value.size == "4vcpu" ? 16384 : 8192
  ephemeral_storage { size_in_gib = 40 }
  execution_role_arn = aws_iam_role.source["${each.key}-execution"].arn
  task_role_arn      = aws_iam_role.source["${each.key}-task"].arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }
  container_definitions = jsonencode([{
    name        = "source", image = each.value.image, essential = true,
    entryPoint  = ["python", "-B", "scripts/place_ops/source_job.py"],
    secrets     = [for key in ["PLACE_REPORT_DSN", "PLACE_CORE_DSN"] : { name = key, valueFrom = each.value.reader }],
    environment = [{ name = "REPORT_BUCKET", value = local.data_bucket }, { name = "SOURCE_TARGET", value = each.value.spec_json }, { name = "PLACE_REPORT_SMALL", value = "1" }],
    logConfiguration = { logDriver = "awslogs", options = { "awslogs-group" = aws_cloudwatch_log_group.source[each.key].name,
    "awslogs-region" = var.aws_region, "awslogs-stream-prefix" = "source" } }
  }])
}
resource "aws_iam_role_policy" "source_flow" {
  for_each = var.source_jobs
  role     = aws_iam_role.source["${each.key}-workflow"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "ecs:RunTask", Resource = aws_ecs_task_definition.source[each.key].arn, Condition = { ArnEquals = { "ecs:cluster" = local.cluster_arn } } },
    { Effect = "Allow", Action = ["ecs:DescribeTasks", "ecs:StopTask"], Resource = local.task_arn },
    { Effect = "Allow", Action = "iam:PassRole", Resource = [for kind in ["task", "execution"] : aws_iam_role.source["${each.key}-${kind}"].arn],
    Condition = { StringEquals = { "iam:PassedToService" = "ecs-tasks.amazonaws.com" } } },
    { Effect = "Allow", Action = ["events:PutTargets", "events:PutRule", "events:DescribeRule"], Resource = local.sync_rule_arn }
  ] })
}
resource "aws_sfn_state_machine" "source" {
  for_each   = var.source_jobs
  name       = "shgtrip-source-${lower(each.key)}"
  role_arn   = aws_iam_role.source["${each.key}-workflow"].arn
  depends_on = [aws_iam_role_policy.source_task, aws_iam_role_policy.source_execution, aws_iam_role_policy.source_flow]
  lifecycle {
    precondition {
      condition     = try(jsondecode(file("${local.countries}/${each.key}.json")).enabled == true, false)
      error_message = "비활성 국가의 원천 작업은 만들 수 없습니다."
    }
  }
  definition = jsonencode({
    StartAt = "Check", TimeoutSeconds = each.value.timeout + 360,
    States = {
      Check = { Type = "Choice", Choices = [{ Variable = "$.target", StringEquals = sha256(each.value.spec_json), Next = "Source" }], Default = "Failed" },
      Source = { Type = "Task", Resource = "arn:aws:states:::ecs:runTask.sync", TimeoutSeconds = each.value.timeout + 300,
        Parameters = { Cluster = local.cluster_arn, TaskDefinition = aws_ecs_task_definition.source[each.key].arn, LaunchType = "FARGATE",
          NetworkConfiguration = { AwsvpcConfiguration = { Subnets = tolist(var.existing.private_subnets),
        SecurityGroups = [var.existing.security_group], AssignPublicIp = "DISABLED" } } }, Next = "Status"
      },
      Status = { Type = "Choice", Choices = [{ Variable = "$.Containers[0].ExitCode", NumericEquals = 0, Next = "Done" }], Default = "Failed" },
      Done   = { Type = "Succeed" }, Failed = { Type = "Fail", Error = "SourceReviewRequired" }
    }
  })
}
resource "aws_iam_role_policy" "source_scheduler" {
  for_each = var.source_jobs
  role     = aws_iam_role.source["${each.key}-scheduler"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "states:StartExecution", Resource = aws_sfn_state_machine.source[each.key].arn }
  ] })
}
resource "aws_scheduler_schedule" "source" {
  for_each                     = var.source_jobs
  name                         = "shgtrip-source-${lower(each.key)}"
  state                        = "DISABLED"
  schedule_expression          = each.value.schedule
  schedule_expression_timezone = "Asia/Seoul"
  depends_on                   = [aws_iam_role_policy.source_scheduler]
  flexible_time_window { mode = "OFF" }
  target {
    arn      = aws_sfn_state_machine.source[each.key].arn
    role_arn = aws_iam_role.source["${each.key}-scheduler"].arn
    input    = jsonencode({ target = sha256(each.value.spec_json) })
    retry_policy { maximum_retry_attempts = 0 }
  }
}

resource "aws_cloudwatch_metric_alarm" "source_failure" {
  for_each            = var.source_jobs
  alarm_name          = "shgtrip-place-${lower(each.key)}-source-failure"
  namespace           = "AWS/States"
  metric_name         = "ExecutionsFailed"
  dimensions          = { StateMachineArn = aws_sfn_state_machine.source[each.key].arn }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [local.alert_arn]
}
