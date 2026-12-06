mock_provider "aws" {
  mock_resource "aws_sfn_state_machine" {
    defaults = { arn = "arn:aws:states:ap-northeast-2:136497099467:stateMachine:mock" }
  }
  mock_resource "aws_ecs_task_definition" {
    defaults = { arn = "arn:aws:ecs:ap-northeast-2:136497099467:task-definition/mock:1" }
  }
  mock_resource "aws_iam_role" {
    defaults = { arn = "arn:aws:iam::136497099467:role/mock" }
  }
}
variables {
  existing = {
    security_group  = "sg-0123456789abcdef0"
    private_subnets = ["subnet-0123456789abcdef0"]
  }
}

run "empty" {
  command = plan
  assert {
    condition     = length(aws_scheduler_schedule.phase6_report) == 0 && length(aws_iam_role.report) == 0
    error_message = "초기 실행 대상 없음"
  }
}
run "country" {
  command = apply
  variables {
    phase6_report_targets = { KR = {
      workflow_arn       = "arn:aws:states:ap-northeast-2:136497099467:stateMachine:shgtrip-report-kr"
      scheduler_role_arn = "arn:aws:iam::136497099467:role/shgtrip-report-scheduler-kr"
      version_id         = "test-v1"
      policy_version_id  = "test-v2"
      sha256             = sha256("bundle")
      policy_sha256      = sha256("policy")
      schedule           = "rate(1 day)"
    } }
    phase6_runtime = { KR = {
      image         = "136497099467.dkr.ecr.ap-northeast-2.amazonaws.com/shgtrip-batch@sha256:${sha256("image")}"
      reader_secret = "arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/report-reader-kr-123456"
      generation    = 1
      timeout       = 900
      rebuild       = { selected = 100000, selection_sha256 = sha256("selection"), result_catalog_sha256 = sha256("catalog"), policy_sha256 = sha256("rules"), selection_logic_sha256 = sha256("logic") }
    } }
    source_jobs = { KR = { image = "136497099467.dkr.ecr.ap-northeast-2.amazonaws.com/shgtrip-batch@sha256:${sha256("image")}",
      reader = "arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/report-reader-kr-123456",
    spec_json = jsonencode({ country = "KR", timeout = 900, legacy_drained = true }), schedule = "rate(1 day)", timeout = 900 } }
    catalog_read_pins = [
      { country = "KR", sha256 = sha256("catalog"), version = "catalog-v1" },
      { country = "KR", sha256 = sha256("previous"), version = "old" }
    ]
    country_resources = { KR = { cpu = 2048, memory = 8192, disk = 40 } }
    releases = { KR = {
      image     = "136497099467.dkr.ecr.ap-northeast-2.amazonaws.com/shgtrip-batch@sha256:${sha256("release")}"
      spec_json = jsonencode({ country = "KR", baseline = sha256("baseline"), membership = sha256("membership"), changed = 1, previous_pin = [1, sha256("previous"), "old"], previous = sha256("previous"), backup = sha256("undo"), backup_version = "backup-v1", catalog_version = "catalog-v1", catalog = sha256("catalog"), report_run = sha256("report"), selection_logic_sha256 = sha256("logic"), generation = 2 })
      roles = { for stage in ["apply", "publish", "confirm", "enrich", "embed", "reconcile", "rollback"] : stage => {
        timeout = 900, secrets = { PLACE_RELEASE_DSN = "arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/place/kr/${stage}/dsn-123456" }
      } }
    } }
  }
  assert {
    condition     = aws_scheduler_schedule.phase6_report["KR"].state == "DISABLED" && length(aws_iam_role.report) == 4 && length(aws_sfn_state_machine.report) == 1 && aws_ecs_task_definition.report["KR"].runtime_platform[0].cpu_architecture == "ARM64"
    error_message = "권한 분리 및 비활성 상태 필요"
  }
  assert {
    condition = anytrue([
      for setting in jsondecode(aws_ecs_task_definition.report["KR"].container_definitions)[0].environment :
      try(setting.name == "REPORT_TARGET" && jsondecode(setting.value).rebuild.selection_logic_sha256 == sha256("logic"), false)
    ])
    error_message = "읽기 전용 작업 정의가 승인된 선별 코드의 SHA-256을 받아야 합니다."
  }

  assert {
    condition = (aws_scheduler_schedule.source["KR"].state == "DISABLED" && length(aws_ecs_task_definition.release) == 7 &&
      length(setintersection(keys(jsondecode(aws_sfn_state_machine.release["KR"].definition).States), ["enrich", "embed", "rollback", "reconcile"])) == 0 &&
      jsondecode(aws_sfn_state_machine.release["KR"].definition).States["confirm-result"].Choices[0].Next == "Done" &&
      length(local.release_flow["KR"].stages) == 3 &&
      aws_ecs_task_definition.report["KR"].cpu == "2048" && aws_ecs_task_definition.release["KR-apply"].memory == "8192" &&
      one(aws_ecs_task_definition.report["KR"].ephemeral_storage).size_in_gib == 40 &&
      strcontains(aws_iam_role_policy.stage_task["KR-rollback"].policy, sha256("previous")) &&
      jsondecode(aws_sfn_state_machine.release["KR"].definition).States["publish-result"].Choices[0].Next == "Attestation" &&
    jsondecode(aws_sfn_state_machine.release["KR"].definition).States.AttestationReady.Choices[0].Next == "confirm")
    error_message = "스케줄 비활성과 배포 확인 경계가 필요합니다."
  }

}
run "disabled_country" {
  command = plan
  variables {
    phase6_report_targets = { TW = {
      workflow_arn       = "arn:aws:states:ap-northeast-2:136497099467:stateMachine:shgtrip-report-tw"
      scheduler_role_arn = "arn:aws:iam::136497099467:role/shgtrip-report-scheduler-tw"
      version_id         = "test-v1"
      policy_version_id  = "test-v2"
      sha256             = sha256("bundle")
      policy_sha256      = sha256("policy")
      schedule           = "rate(1 day)"
    } }
    phase6_runtime = { TW = {
      image         = "136497099467.dkr.ecr.ap-northeast-2.amazonaws.com/shgtrip-batch@sha256:${sha256("image")}"
      reader_secret = "arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/report-reader-tw-123456"
      generation    = 1
      timeout       = 900
      rebuild       = { selected = 100000, selection_sha256 = sha256("selection"), result_catalog_sha256 = sha256("catalog"), policy_sha256 = sha256("rules") }
    } }
  }
  expect_failures = [aws_scheduler_schedule.phase6_report["TW"]]
}

run "only_approved_versions" {
  command = plan
  variables {
    catalog_read_pins = [for v in ["current", "previous"] : { country = "KR", sha256 = sha256(v), version = v }]
  }
  assert {
    condition = alltrue([for s in jsondecode(aws_iam_role_policy.catalog_consumption[0].policy).Statement :
      s.Effect == "Deny" ? contains(s.Action, "s3:DeleteObjectVersion") : (
        s.Action == "s3:GetObjectVersion" && endswith(s.Resource, "/KR/${sha256(s.Condition.StringEquals["s3:VersionId"])}/kr.parquet")
      )
    ])
    error_message = "객체와 버전은 한 쌍으로 제한합니다."
  }
}
