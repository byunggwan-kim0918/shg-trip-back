# 리비전이 명시된 별도 태스크만 호출한다. 수집 예약이 쓰기 워크플로를 시작할 권한은 없다.
locals {
  release_steps = ["apply", "publish", "confirm"]
  release_specs = { for code, release in var.releases : code => jsondecode(release.spec_json) }
  required_catalog_pins = { for code, spec in local.release_specs : code => concat(
    [{ country = code, sha256 = spec.catalog, version = spec.catalog_version }],
    spec.previous_pin == null ? [] : [{ country = code, sha256 = spec.previous_pin[1], version = spec.previous_pin[2] }]
  ) }
}

resource "aws_iam_role" "release" {
  for_each = local.release_flow
  name     = "shgtrip-place-${lower(each.key)}-release"
  assume_role_policy = jsonencode({
    Version = "2012-10-17", Statement = [{ Effect = "Allow", Action = "sts:AssumeRole",
      Principal = { Service = "states.amazonaws.com" },
      Condition = { StringEquals = { "aws:SourceAccount" = "136497099467" },
        ArnEquals = { "aws:SourceArn" = "arn:aws:states:ap-northeast-2:136497099467:stateMachine:shgtrip-place-${lower(each.key)}-release" }
      }
    }]
  })
}

resource "aws_iam_role_policy" "release" {
  for_each = local.release_flow
  role     = aws_iam_role.release[each.key].id
  policy = jsonencode({
    Version = "2012-10-17", Statement = [
      { Effect = "Allow", Action = "ecs:RunTask", Resource = [for task in each.value.stages : task.task_arn],
      Condition = { ArnEquals = { "ecs:cluster" = local.cluster_arn } } },
      { Effect = "Allow", Action = ["ecs:DescribeTasks", "ecs:StopTask"], Resource = local.task_arn },
      { Effect = "Allow", Action = "s3:ListBucket", Resource = local.data_bucket_arn,
      Condition = { StringEquals = { "s3:prefix" = "phase6/release/${each.key}/attestation/${each.value.release}.json" } } },
      { Effect = "Allow", Action = "iam:PassRole", Resource = flatten([for task in each.value.stages : [task.task_role, task.execution_role]]),
      Condition = { StringEquals = { "iam:PassedToService" = "ecs-tasks.amazonaws.com" } } },
      { Effect = "Allow", Action = ["events:PutTargets", "events:PutRule", "events:DescribeRule"], Resource = local.sync_rule_arn }
    ]
  })
}

resource "aws_sfn_state_machine" "release" {
  for_each   = local.release_flow
  name       = "shgtrip-place-${lower(each.key)}-release"
  role_arn   = aws_iam_role.release[each.key].arn
  depends_on = [aws_iam_role_policy.release, aws_iam_role_policy.stage_task, aws_iam_role_policy.stage_execution]
  lifecycle {
    precondition {
      condition = alltrue([for pin in local.required_catalog_pins[each.key] :
        contains(var.catalog_read_pins, pin)
      ])
      error_message = "현재판과 복구판 모두 앱의 객체별 읽기 권한이 필요합니다."
    }
    precondition {
      condition     = contains(keys(var.phase6_runtime), each.key) && try(jsondecode(file("${local.countries}/${each.key}.json")).enabled == true, false)
      error_message = "해당 국가 보고 경로와 활성 국가 설정을 먼저 검증해야 합니다."
    }
  }
  definition = jsonencode({
    StartAt        = "CheckApproval"
    TimeoutSeconds = sum([for task in each.value.stages : task.seconds + 300]) + 7260
    States = merge({
      CheckApproval = { Type = "Choice", Choices = [{ Variable = "$.release", StringEquals = each.value.release, Next = "apply" }], Default = "Failed" },
      Attestation = { Type = "Task", Resource = "arn:aws:states:::aws-sdk:s3:listObjectsV2", TimeoutSeconds = 15,
        Parameters = { Bucket = local.data_bucket, Prefix = "phase6/release/${each.key}/attestation/${each.value.release}.json", MaxKeys = 1 },
      Next = "AttestationReady" },
      AttestationReady = { Type = "Choice", Choices = [{ And = [{ Variable = "$.KeyCount", NumericEquals = 1 },
        { Variable = "$.Contents[0].Key", StringEquals = "phase6/release/${each.key}/attestation/${each.value.release}.json" }], Next = "confirm" }],
      Default = "WaitForConsumer" },
      WaitForConsumer = { Type = "Wait", Seconds = 60, Next = "Attestation" },
      Done            = { Type = "Succeed" }, Failed = { Type = "Fail", Error = "PlaceReleaseNeedsReview" }
      },
      { for step, task in each.value.stages : step => {
        Type = "Task", Resource = "arn:aws:states:::ecs:runTask.sync", TimeoutSeconds = task.seconds + 300,
        Parameters = { Cluster = local.cluster_arn, TaskDefinition = task.task_arn, LaunchType = "FARGATE",
          NetworkConfiguration = { AwsvpcConfiguration = { Subnets = tolist(var.existing.private_subnets),
        SecurityGroups = [var.existing.security_group], AssignPublicIp = "DISABLED" } } },
        Next = "${step}-result", Catch = [{ ErrorEquals = ["States.ALL"], Next = "Failed" }]
      } },
      { for index, step in local.release_steps : "${step}-result" => {
        Type = "Choice", Choices = [{ Variable = "$.Containers[0].ExitCode", NumericEquals = 0,
        Next = step == "publish" ? "Attestation" : index + 1 < length(local.release_steps) ? local.release_steps[index + 1] : "Done" }], Default = "Failed"
      } }
    )
  })
}

resource "aws_cloudwatch_metric_alarm" "release_failure" {
  for_each            = local.release_flow
  alarm_name          = "shgtrip-place-${lower(each.key)}-release-failure"
  namespace           = "AWS/States"
  metric_name         = "ExecutionsFailed"
  dimensions          = { StateMachineArn = aws_sfn_state_machine.release[each.key].arn }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = [local.alert_arn]
}
