variable "releases" {
  type = map(object({
    image     = string
    spec_json = string
    roles = map(object({
      timeout = number
      secrets = map(string)
    }))
  }))
  default = {}
  validation {
    condition = alltrue([for code, r in var.releases :
      can(regex("^[A-Z]{2}$", code)) &&
      can(regex("^136497099467[.]dkr[.]ecr[.]ap-northeast-2[.]amazonaws[.]com/shgtrip-batch@sha256:[0-9a-f]{64}$", r.image)) &&
      try(jsondecode(r.spec_json).country == code &&
        can(regex("^[0-9a-f]{64}$", jsondecode(r.spec_json).catalog)) &&
        can(regex("^[0-9a-f]{64}$", jsondecode(r.spec_json).report_run)) &&
      can(regex("^[0-9a-f]{64}$", jsondecode(r.spec_json).selection_logic_sha256)), false) && length(setsubtract(["apply", "publish", "confirm", "enrich", "embed"], keys(r.roles))) == 0 &&
      length(setsubtract(keys(r.roles), ["apply", "publish", "confirm", "enrich", "embed", "reconcile"])) == 0 &&
      alltrue([for step, definition in r.roles :
        definition.timeout >= 60 && definition.timeout <= 43200 && floor(definition.timeout) == definition.timeout &&
        contains(keys(definition.secrets), "PLACE_RELEASE_DSN") &&
        alltrue([for key, arn in definition.secrets :
          (key == "PLACE_RELEASE_DSN" || (contains(["enrich", "embed"], step) && contains([
            "DB_HOST", "DB_PORT", "SPRING_DATASOURCE_URL", "DB_USERNAME", "DB_PASSWORD", "REDIS_HOST", "REDIS_PORT", "VALKEY_URL", "ANTHROPIC_API_KEY", "OPENAI_API_KEY"
          ], key))) &&
          can(regex("^arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/place/${lower(code)}/${step}/[A-Za-z0-9_/-]+-[A-Za-z0-9]{6}$", arn))
        ])
      ])
    ])
    error_message = "단계별 전용 보안값, 승인 국가, 이미지 다이제스트 및 실행 상한이 필요합니다."
  }
}

locals {
  release_tasks = merge([for code, r in var.releases : {
    for step, task in r.roles : "${code}-${step}" => merge(task, { code = code, step = step, image = r.image, spec = r.spec_json })
  }]...)
  release_flow = { for code, r in var.releases : code => {
    release = sha256(r.spec_json)
    stages = { for step, v in r.roles : step => {
      task_arn       = aws_ecs_task_definition.release["${code}-${step}"].arn
      task_role      = aws_iam_role.stage_task["${code}-${step}"].arn
      execution_role = aws_iam_role.stage_execution["${code}-${step}"].arn
      seconds        = v.timeout
    } if contains(local.release_steps, step) }
  } }
  ecs_role_trust = jsonencode({ Version = "2012-10-17", Statement = [{
    Effect    = "Allow", Action = "sts:AssumeRole", Principal = { Service = "ecs-tasks.amazonaws.com" },
    Condition = { StringEquals = { "aws:SourceAccount" = "136497099467" } }
  }] })
}
resource "aws_iam_role" "stage_task" {
  for_each           = local.release_tasks
  name               = "shgtrip-place-${lower(each.key)}-task"
  assume_role_policy = local.ecs_role_trust
}
resource "aws_iam_role" "stage_execution" {
  for_each           = local.release_tasks
  name               = "shgtrip-place-${lower(each.key)}-execution"
  assume_role_policy = local.ecs_role_trust
}
resource "aws_cloudwatch_log_group" "stage" {
  for_each          = var.releases
  name              = "/ecs/shgtrip/place-release/${each.key}"
  retention_in_days = 14
}
resource "aws_iam_role_policy" "stage_execution" {
  for_each = local.release_tasks
  role     = aws_iam_role.stage_execution[each.key].id
  policy = jsonencode({ Version = "2012-10-17", Statement = [
    { Effect = "Allow", Action = "secretsmanager:GetSecretValue", Resource = values(each.value.secrets) },
    { Effect = "Allow", Action = "ecr:GetAuthorizationToken", Resource = "*" },
    { Effect = "Allow", Action = ["ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer", "ecr:BatchCheckLayerAvailability"], Resource = local.batch_ecr_arn },
    { Effect = "Allow", Action = ["logs:CreateLogStream", "logs:PutLogEvents"], Resource = "${aws_cloudwatch_log_group.stage[each.value.code].arn}:*" }
  ] })
}
resource "aws_iam_role_policy" "stage_task" {
  for_each = local.release_tasks
  role     = aws_iam_role.stage_task[each.key].id
  policy = jsonencode({ Version = "2012-10-17", Statement = concat([
    { Effect = "Allow", Action = "s3:ListBucket", Resource = local.data_bucket_arn,
    Condition = { StringEquals = { "s3:prefix" = "phase6/release/${each.value.code}/control.json" } } },
    { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = "${local.data_bucket_arn}/phase6/release/${each.value.code}/control.json" }
    ], each.value.step == "apply" ? [
    { Effect = "Allow", Action = ["s3:GetObjectVersion"], Resource = [
      "${local.data_bucket_arn}/phase6/report/${each.value.code}/results/${jsondecode(each.value.spec).report_run}/manifest.json",
    "${local.data_bucket_arn}/phase6/release/${each.value.code}/inputs/${jsondecode(each.value.spec).catalog}.parquet"] },
    { Effect = "Allow", Action = ["s3:GetObject", "s3:GetObjectVersion", "s3:PutObject"], Resource = ["${local.data_bucket_arn}/catalog/releases/${each.value.code}/${jsondecode(each.value.spec).catalog}/${lower(each.value.code)}.parquet"] }
    ] : contains(["confirm", "enrich", "embed", "reconcile"], each.value.step) ? [
    { Effect = "Allow", Action = ["s3:GetObject"], Resource = ["${local.data_bucket_arn}/phase6/release/${each.value.code}/attestation/${sha256(each.value.spec)}.json"] }
  ] : []) })
}
resource "aws_ecs_task_definition" "release" {
  for_each                 = local.release_tasks
  family                   = "shgtrip-place-${lower(each.key)}"
  network_mode             = "awsvpc"
  requires_compatibilities = ["FARGATE"]
  cpu                      = 1024
  memory                   = 4096
  execution_role_arn       = aws_iam_role.stage_execution[each.key].arn
  task_role_arn            = aws_iam_role.stage_task[each.key].arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }
  container_definitions = jsonencode([{
    name       = each.value.step, image = each.value.image, essential = true,
    entryPoint = ["python", "-B", "scripts/place_ops/release_job.py"],
    secrets    = [for key, arn in each.value.secrets : { name = key, valueFrom = arn }],
    environment = [
      { name = "REPORT_BUCKET", value = local.data_bucket },
      { name = "PLACE_RELEASE_SPEC", value = each.value.spec },
      { name = "PLACE_RELEASE_STAGE", value = each.value.step },
      { name = "PLACE_RELEASE_TIMEOUT", value = tostring(each.value.timeout) },
      { name = "PLACE_RELEASE_GRANT", value = jsonencode({ country = each.value.code, stage = each.value.step, release = sha256(each.value.spec) }) },
    ],
    logConfiguration = { logDriver = "awslogs", options = { "awslogs-group" = aws_cloudwatch_log_group.stage[each.value.code].name,
    "awslogs-region" = var.aws_region, "awslogs-stream-prefix" = "release" } }
  }])
}
