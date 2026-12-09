# 운영 서비스와 별도의 Terraform 상태를 사용한다.
variable "phase6_runtime" {
  type = map(object({
    image         = string
    reader_secret = string
    generation    = number
    timeout       = number
    rebuild = object({
      selected               = number
      selection_sha256       = string
      selection_logic_sha256 = optional(string)
      result_catalog_sha256  = string
      policy_sha256          = string
    })
  }))
  default = {}
  validation {
    condition = alltrue([for code, r in var.phase6_runtime :
      can(regex("^[A-Z]{2}$", code)) &&
      can(regex("^136497099467[.]dkr[.]ecr[.]ap-northeast-2[.]amazonaws[.]com/shgtrip-batch@sha256:[0-9a-f]{64}$", r.image)) &&
      can(regex("^arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/report-reader-${lower(code)}-[A-Za-z0-9]{6}$", r.reader_secret)) &&
      r.generation >= 1 && floor(r.generation) == r.generation && r.timeout >= 60 && r.timeout <= 3600 && floor(r.timeout) == r.timeout &&
      r.rebuild.selected > 0 && floor(r.rebuild.selected) == r.rebuild.selected &&
      (r.rebuild.selection_logic_sha256 == null || can(regex("^[0-9a-f]{64}$", r.rebuild.selection_logic_sha256))) &&
      alltrue([for hash in [r.rebuild.selection_sha256, r.rebuild.result_catalog_sha256, r.rebuild.policy_sha256] : can(regex("^[0-9a-f]{64}$", hash))])
    ])
    error_message = "국가별 전용 읽기 계정, 이미지 다이제스트, 실행 제한 및 검증된 재적재 결과가 필요합니다."
  }
}

locals {
  report_roles = merge([for code, r in var.phase6_runtime : {
    for role, service in { task = "ecs-tasks", execution = "ecs-tasks", workflow = "states", scheduler = "scheduler" } :
    "${role}-${code}" => { code = code, role = role, service = service }
  }]...)
  report_done   = { for c, r in var.phase6_runtime : c => "phase6/report/${c}/results/ready/${r.generation}/${var.phase6_report_targets[c].sha256}/${var.phase6_report_targets[c].policy_sha256}/done" }
  report_prefix = { for c, r in var.phase6_runtime : c => "${local.data_bucket_arn}/phase6/report/${c}" }
}
resource "aws_iam_role" "report" {
  for_each = local.report_roles
  name     = "shgtrip-report-${lower(each.key)}"
  assume_role_policy = jsonencode({ Version = "2012-10-17", Statement = [{
    Effect    = "Allow", Action = "sts:AssumeRole", Principal = { Service = "${each.value.service}.amazonaws.com" },
    Condition = { StringEquals = { "aws:SourceAccount" = "136497099467" } }
  }] })
}
resource "aws_cloudwatch_log_group" "report" {
  for_each          = var.phase6_runtime
  name              = "/ecs/shgtrip/report/${each.key}"
  retention_in_days = 14
}
resource "aws_iam_role_policy" "report_execution" {
  for_each = var.phase6_runtime
  role     = aws_iam_role.report["execution-${each.key}"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "secretsmanager:GetSecretValue", Resource = each.value.reader_secret },
    { Effect = "Allow", Action = "ecr:GetAuthorizationToken", Resource = "*" },
    { Effect = "Allow", Action = ["ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer", "ecr:BatchCheckLayerAvailability"], Resource = local.batch_ecr_arn },
    { Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "${aws_cloudwatch_log_group.report[each.key].arn}:*" }
  ] })
}
resource "aws_iam_role_policy" "report_data" {
  for_each = var.phase6_runtime
  role     = aws_iam_role.report["task-${each.key}"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "s3:ListBucket", Resource = local.data_bucket_arn, Condition = { StringEquals = { "s3:prefix" = "phase6/report/${each.key}/control.json" } } },
    { Effect = "Allow", Action = ["s3:GetObjectVersion", "s3:GetObject"], Resource = [
      "${local.report_prefix[each.key]}/inputs/${var.phase6_report_targets[each.key].sha256}/catalog.tar",
    "${local.report_prefix[each.key]}/inputs/${var.phase6_report_targets[each.key].policy_sha256}/*"] },
    { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = ["${local.report_prefix[each.key]}/control.json", "${local.report_prefix[each.key]}/results/*"] }
  ] })
}
resource "aws_ecs_task_definition" "report" {
  for_each                 = var.phase6_runtime
  family                   = "shgtrip-report-${lower(each.key)}"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = try(var.country_resources[each.key].cpu, 1024)
  memory                   = try(var.country_resources[each.key].memory, 4096)
  dynamic "ephemeral_storage" {
    for_each = try(var.country_resources[each.key].disk, 20) > 20 ? [var.country_resources[each.key].disk] : []
    content { size_in_gib = ephemeral_storage.value }
  }
  execution_role_arn = aws_iam_role.report["execution-${each.key}"].arn
  task_role_arn      = aws_iam_role.report["task-${each.key}"].arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }
  container_definitions = jsonencode([{
    name       = "report", image = each.value.image, essential = true,
    entryPoint = ["python", "-B", "scripts/place_ops/report_worker.py"],
    secrets    = [{ name = "PLACE_REPORT_DSN", valueFrom = each.value.reader_secret }],
    environment = [
      { name = "PLACE_REPORT_SMALL", value = "1" },
      { name = "REPORT_BUCKET", value = local.data_bucket },
      { name = "REPORT_TARGET", value = jsonencode(merge(local.phase6_report_pins[each.key], {
        country    = each.key, generation = each.value.generation, timeout = each.value.timeout, rebuild = each.value.rebuild,
        version_id = var.phase6_report_targets[each.key].version_id, policy_version_id = var.phase6_report_targets[each.key].policy_version_id
      })) }
    ],
    logConfiguration = { logDriver = "awslogs", options = { "awslogs-group" = aws_cloudwatch_log_group.report[each.key].name, "awslogs-region" = var.aws_region, "awslogs-stream-prefix" = "report" } }
  }])
}
resource "aws_iam_role_policy" "report_flow" {
  for_each = var.phase6_runtime
  role     = aws_iam_role.report["workflow-${each.key}"].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "s3:ListBucket", Resource = local.data_bucket_arn, Condition = { StringEquals = { "s3:prefix" = local.report_done[each.key] } } },
    { Effect = "Allow", Action = "ecs:RunTask", Resource = aws_ecs_task_definition.report[each.key].arn, Condition = { ArnEquals = { "ecs:cluster" = local.cluster_arn } } },
    { Effect = "Allow", Action = ["ecs:DescribeTasks", "ecs:StopTask"], Resource = "arn:aws:ecs:ap-northeast-2:136497099467:task/${local.cluster_name}/*", Condition = { ArnEquals = { "ecs:cluster" = local.cluster_arn } } },
    { Effect = "Allow", Action = "iam:PassRole", Resource = [for role in ["task", "execution"] : aws_iam_role.report["${role}-${each.key}"].arn], Condition = { StringEquals = { "iam:PassedToService" = "ecs-tasks.amazonaws.com" } } },
    { Effect = "Allow", Action = ["events:PutTargets", "events:PutRule", "events:DescribeRule"], Resource = "arn:aws:events:ap-northeast-2:136497099467:rule/StepFunctionsGetEventsForECSTaskRule" }
  ] })
}
resource "aws_sfn_state_machine" "report" {
  for_each   = var.phase6_runtime
  name       = "shgtrip-report-${lower(each.key)}"
  role_arn   = aws_iam_role.report["workflow-${each.key}"].arn
  depends_on = [aws_iam_role_policy.report_flow, aws_iam_role_policy.report_data, aws_iam_role_policy.report_execution]
  definition = jsonencode({
    StartAt = "Check", TimeoutSeconds = each.value.timeout + 360,
    States = {
      Check = { Type = "Choice", Choices = [{ And = [for k, v in merge(local.phase6_report_pins[each.key], {
        country           = each.key, mode = "report", version_id = var.phase6_report_targets[each.key].version_id,
        policy_version_id = var.phase6_report_targets[each.key].policy_version_id
      }) : { Variable = "$.${k}", StringEquals = v }], Next = "Lookup" }], Default = "Rejected" },
      Lookup = { Type = "Task", Resource = "arn:aws:states:::aws-sdk:s3:listObjectsV2", TimeoutSeconds = 15,
      Parameters = { Bucket = local.data_bucket, Prefix = local.report_done[each.key], MaxKeys = 1 }, Next = "Changed" },
      Changed = { Type = "Choice", Choices = [{ And = [{ Variable = "$.KeyCount", NumericEquals = 1 }, { Variable = "$.Contents[0].Key", StringEquals = local.report_done[each.key] }], Next = "Done" }], Default = "Report" },
      Report = { Type = "Task", Resource = "arn:aws:states:::ecs:runTask.sync", TimeoutSeconds = each.value.timeout + 300,
        Parameters = { Cluster = local.cluster_arn, TaskDefinition = aws_ecs_task_definition.report[each.key].arn, LaunchType = "FARGATE",
        NetworkConfiguration = { AwsvpcConfiguration = { Subnets = tolist(var.existing.private_subnets), SecurityGroups = [var.existing.security_group], AssignPublicIp = "DISABLED" } } },
      Next = "Exit", Catch = [{ ErrorEquals = ["States.ALL"], ResultPath = null, Next = "Rejected" }] },
      Exit = { Type = "Choice", Choices = [{ Variable = "$.Containers[0].ExitCode", NumericEquals = 0, Next = "Done" }], Default = "Rejected" },
      Done = { Type = "Succeed" }, Rejected = { Type = "Fail", Error = "ReportFailed" }
    }
  })
}
resource "aws_iam_role_policy" "report_schedule" {
  for_each = var.phase6_runtime
  role     = aws_iam_role.report["scheduler-${each.key}"].id
  policy   = jsonencode({ Version = "2012-10-17", Statement = [{ Effect = "Allow", Action = "states:StartExecution", Resource = aws_sfn_state_machine.report[each.key].arn }] })
}
resource "aws_cloudwatch_metric_alarm" "report_failure" {
  for_each            = var.phase6_runtime
  alarm_name          = "shgtrip-report-${lower(each.key)}-failure"
  namespace           = "AWS/States"
  metric_name         = "ExecutionsFailed"
  dimensions          = { StateMachineArn = aws_sfn_state_machine.report[each.key].arn }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [local.alert_arn]
}
