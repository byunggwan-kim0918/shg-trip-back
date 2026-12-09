locals {
  maintenance_tasks = {
    for key, task in local.release_tasks : key => task if task.maintenance_schedule != null
  }
}

resource "aws_iam_role" "maintenance_scheduler" {
  for_each = local.maintenance_tasks
  name     = "shgtrip-place-${lower(each.key)}-scheduler"
  assume_role_policy = jsonencode({
    Version = "2012-10-17", Statement = [{
      Effect = "Allow", Action = "sts:AssumeRole", Principal = { Service = "scheduler.amazonaws.com" },
      Condition = {
        StringEquals = { "aws:SourceAccount" = "136497099467" }
        ArnEquals    = { "aws:SourceArn" = "arn:aws:scheduler:${var.aws_region}:136497099467:schedule-group/default" }
      }
    }]
  })
}

resource "aws_iam_role_policy" "maintenance_scheduler" {
  for_each = local.maintenance_tasks
  role     = aws_iam_role.maintenance_scheduler[each.key].id
  policy = jsonencode({
    Version = "2012-10-17", Statement = [
      { Effect = "Allow", Action = "ecs:RunTask", Resource = aws_ecs_task_definition.release[each.key].arn,
      Condition = { ArnEquals = { "ecs:cluster" = local.cluster_arn } } },
      { Effect   = "Allow", Action = "iam:PassRole",
        Resource = [aws_iam_role.stage_task[each.key].arn, aws_iam_role.stage_execution[each.key].arn],
      Condition = { StringEquals = { "iam:PassedToService" = "ecs-tasks.amazonaws.com" } } }
    ]
  })
}

resource "aws_scheduler_schedule" "maintenance" {
  for_each                     = local.maintenance_tasks
  name                         = "shgtrip-place-${lower(each.key)}"
  state                        = "DISABLED"
  schedule_expression          = each.value.maintenance_schedule
  schedule_expression_timezone = "Asia/Seoul"
  depends_on                   = [aws_iam_role_policy.maintenance_scheduler]

  flexible_time_window { mode = "OFF" }

  target {
    arn      = local.cluster_arn
    role_arn = aws_iam_role.maintenance_scheduler[each.key].arn
    input = replace(jsonencode({
      containerOverrides = [{
        name        = each.value.step
        environment = [{ name = "PLACE_MAINTENANCE_TIME", value = "<aws.scheduler.scheduled-time>" }]
      }]
    }), "\\u003caws.scheduler.scheduled-time\\u003e", "<aws.scheduler.scheduled-time>")
    ecs_parameters {
      task_definition_arn = aws_ecs_task_definition.release[each.key].arn
      launch_type         = "FARGATE"
      task_count          = 1
      network_configuration {
        subnets          = tolist(var.existing.private_subnets)
        security_groups  = [var.existing.security_group]
        assign_public_ip = false
      }
    }
    retry_policy {
      maximum_event_age_in_seconds = 300
      maximum_retry_attempts       = 0
    }
  }
}
