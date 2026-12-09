# 나라별 장소 교체를 실행하는 일회성 태스크. scripts/place_ops/operate.py가 단계와 대상을 실행 때 넘긴다.

# 배치 저장소는 배포마다 이미지가 쌓여 오래된 것이 지워진다. 며칠 뒤의 rollback도 같은 이미지를 써야 한다.
resource "aws_ecr_repository" "place_release" {
  name                 = "${var.project}-place-release"
  image_tag_mutability = "MUTABLE"

  image_scanning_configuration {
    scan_on_push = true
  }

  tags = { Project = var.project, Env = var.env }
}

resource "aws_iam_role" "place_release_task" {
  name               = "${var.project}-place-release-task-role"
  assume_role_policy = data.aws_iam_policy_document.ecs_assume_role.json

  tags = { Project = var.project, Env = var.env }
}

resource "aws_iam_role_policy" "place_release_task" {
  name = "${var.project}-place-release-task-policy"
  role = aws_iam_role.place_release_task.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = ["s3:GetObject", "s3:GetObjectVersion"]
        Resource = [
          "${aws_s3_bucket.data.arn}/catalog/releases/*",
          "${aws_s3_bucket.data.arn}/phase6/release/*",
        ]
      },
      {
        Effect = "Allow"
        Action = ["s3:PutObject", "s3:PutObjectTagging"]
        Resource = [
          "${aws_s3_bucket.data.arn}/catalog/releases/*/archive/*",
          "${aws_s3_bucket.data.arn}/phase6/release/*",
        ]
      },
      {
        # 제어 기록이 아직 없는지를 403이 아니라 빈 목록으로 알아야 한다.
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = [aws_s3_bucket.data.arn]
        Condition = { StringLike = { "s3:prefix" = ["phase6/release/*"] } }
      }
    ]
  })
}

resource "aws_ecs_task_definition" "place_release" {
  family                   = "${var.project}-place-release"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "1024"
  memory                   = "4096"
  execution_role_arn       = aws_iam_role.ecs_execution.arn
  task_role_arn            = aws_iam_role.place_release_task.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name = "release"
    # 실행 전에 operate.py image로 올린다.
    image = "${aws_ecr_repository.place_release.repository_url}:current"

    environment = [
      { name = "REPORT_BUCKET", value = aws_s3_bucket.data.bucket },
      # 접속 정보는 libpq 환경변수로 받는다.
      { name = "PLACE_RELEASE_DSN", value = "dbname=trip" },
      { name = "AWS_REGION", value = var.aws_region },
    ]

    secrets = [
      { name = "PGHOST", valueFrom = "${aws_secretsmanager_secret.app_prod.arn}:DB_HOST::" },
      { name = "PGPORT", valueFrom = "${aws_secretsmanager_secret.app_prod.arn}:DB_PORT::" },
      { name = "PGUSER", valueFrom = "${aws_secretsmanager_secret.app_prod.arn}:DB_USERNAME::" },
      { name = "PGPASSWORD", valueFrom = "${aws_secretsmanager_secret.app_prod.arn}:DB_PASSWORD::" },
    ]

    logConfiguration = {
      logDriver = "awslogs"
      options = {
        "awslogs-group"         = aws_cloudwatch_log_group.batch.name
        "awslogs-region"        = var.aws_region
        "awslogs-stream-prefix" = "place-release"
      }
    }

    essential = true
  }])

  tags = { Project = var.project, Env = var.env }
}
