# ── ECS 서비스 ────────────────────────────────────────────────────────────────
# 서비스 리비전은 배포가 전환한다. 배포는 Git의 운영 태스크 설정과 대조한다.
# Terraform에서 태스크 정의를 바꾸면 적용 후 승인된 새 리비전으로 배포를 수동 실행한다.
# 앱·웹은 한 대라 태스크 장애 시 교체될 때까지 응답이 없다. 배포는 새 태스크가 정상이 된 뒤 옛 태스크를 내린다.

resource "aws_ecs_service" "app" {
  name            = "shgtrip-app"
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.road_national.arn
  desired_count   = 1
  launch_type     = "FARGATE"

  # Spring 기동(이미지 pull 포함 약 1분) + 타깃 정상 판정(15초×2)
  health_check_grace_period_seconds = 180
  availability_zone_rebalancing     = "ENABLED"

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.app.arn
    container_name   = "app"
    container_port   = 8080
  }

  network_configuration {
    subnets          = local.private_subnet_ids
    security_groups  = [aws_security_group.app.id]
    assign_public_ip = false
  }

  tags = {
    Project   = var.project
    Env       = var.env
    ManagedBy = "manual"
  }

  lifecycle {
    # 점검으로 내려 둔 서비스를 apply가 다시 올리지 않는다.
    ignore_changes = [task_definition, desired_count]
  }
}

resource "aws_ecs_service" "web" {
  name            = "shgtrip-web"
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.web.arn
  desired_count   = 1
  launch_type     = "FARGATE"

  health_check_grace_period_seconds = 120
  availability_zone_rebalancing     = "ENABLED"

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.web.arn
    container_name   = "web"
    container_port   = 3000
  }

  network_configuration {
    subnets          = local.private_subnet_ids
    security_groups  = [aws_security_group.web.id]
    assign_public_ip = false
  }

  tags = {
    Project   = var.project
    Env       = var.env
    ManagedBy = "manual"
  }

  lifecycle {
    # 점검으로 내려 둔 서비스를 apply가 다시 올리지 않는다.
    ignore_changes = [task_definition, desired_count]
  }
}
