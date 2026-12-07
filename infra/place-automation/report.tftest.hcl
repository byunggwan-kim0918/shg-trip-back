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
      image = "136497099467.dkr.ecr.ap-northeast-2.amazonaws.com/shgtrip-batch@sha256:${sha256("release")}"
      spec_json = jsonencode({ country = "KR", mode = "physical", archive = sha256("archive"), archive_content = sha256("archive-content"),
        selection = sha256("selection"), policy = sha256("policy"), policy_version = "kr-travel-20261206.v1", policy_manifest = sha256("policy-manifest"), physical_logic_sha256 = sha256("physical-logic"),
      physical_references = sha256("refs"), baseline = sha256("baseline"), membership = sha256("membership"), changed = 1, previous_pin = [1, sha256("previous"), "old"], previous = sha256("previous"), backup = sha256("undo"), backup_version = "backup-v1", catalog_version = "catalog-v1", catalog = sha256("catalog"), report = sha256("handoff-manifest"), report_version = "manifest-v1", handoff_checksums = sha256("package"), selected = 30000, catalog_rows = 338328, selection_logic_sha256 = sha256("logic"), generation = 2, api_limit = { enrich = 10, embed = 100 } })
      roles = { for stage in ["apply", "publish", "confirm", "enrich", "embed", "images", "reconcile", "rollback"] : stage => {
        timeout              = 900, secrets = { PLACE_RELEASE_DSN = "arn:aws:secretsmanager:ap-northeast-2:136497099467:secret:shgtrip/place/kr/${stage}/dsn-123456" }
        image_approval       = stage == "images" ? { sha256 = sha256("photos"), object_version = "photos-v2" } : null
        maintenance_schedule = stage == "enrich" ? "cron(10 3 * * ? *)" : stage == "embed" ? "cron(0 4 * * ? *)" : null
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
    condition = (aws_scheduler_schedule.source["KR"].state == "DISABLED" && length(aws_ecs_task_definition.release) == 8 &&
      length(setintersection(keys(jsondecode(aws_sfn_state_machine.release["KR"].definition).States), ["enrich", "embed", "images", "rollback", "reconcile"])) == 0 &&
      jsondecode(aws_sfn_state_machine.release["KR"].definition).States["confirm-result"].Choices[0].Next == "Done" &&
      length(local.release_flow["KR"].stages) == 3 &&
      aws_ecs_task_definition.report["KR"].cpu == "2048" && aws_ecs_task_definition.release["KR-apply"].memory == "8192" &&
      one(aws_ecs_task_definition.report["KR"].ephemeral_storage).size_in_gib == 40 &&
      strcontains(aws_iam_role_policy.stage_task["KR-rollback"].policy, sha256("previous")) &&
      strcontains(aws_iam_role_policy.stage_task["KR-apply"].policy, "/selection/${sha256("selection")}.csv") &&
      strcontains(aws_iam_role_policy.stage_task["KR-apply"].policy, "/selection/${sha256("handoff-manifest")}.json") &&
      !strcontains(aws_iam_role_policy.stage_task["KR-rollback"].policy, "/selection/${sha256("handoff-manifest")}.json") &&
      strcontains(aws_iam_role_policy.stage_task["KR-rollback"].policy, "/archive/${sha256("archive")}.csv.gz") &&
      strcontains(aws_iam_role_policy.stage_task["KR-rollback"].policy, "/undo/${sha256("undo")}.json") &&
      !strcontains(aws_iam_role_policy.stage_task["KR-rollback"].policy, "/selection/${sha256("selection")}.csv") &&
      jsondecode(aws_sfn_state_machine.release["KR"].definition).States["publish-result"].Choices[0].Next == "Attestation" &&
    jsondecode(aws_sfn_state_machine.release["KR"].definition).States.AttestationReady.Choices[0].Next == "confirm")
    error_message = "스케줄 비활성과 배포 확인 경계가 필요합니다."
  }

  assert {
    condition = (
      strcontains(aws_iam_role_policy.stage_task["KR-images"].policy, "/images/${sha256("photos")}.json") &&
      strcontains(aws_iam_role_policy.stage_task["KR-images"].policy, "photos-v2") &&
      !strcontains(aws_iam_role_policy.stage_task["KR-images"].policy, "s3:PutObject") &&
      !strcontains(aws_iam_role_policy.stage_task["KR-images"].policy, "/selection/") &&
      !strcontains(aws_iam_role_policy.stage_task["KR-apply"].policy, "/images/")
    )
    error_message = "사진 태스크만 승인된 사진 객체의 정확한 버전을 읽어야 합니다."
  }

  assert {
    condition = (
      length(aws_scheduler_schedule.maintenance) == 2 &&
      alltrue([for key, schedule in aws_scheduler_schedule.maintenance :
        schedule.state == "DISABLED" &&
        one(schedule.target).ecs_parameters[0].task_definition_arn == aws_ecs_task_definition.release[key].arn &&
        one(schedule.target).retry_policy[0].maximum_retry_attempts == 0 &&
        strcontains(one(schedule.target).input, "<aws.scheduler.scheduled-time>")
      ])
    )
    error_message = "유료 보강 예약은 기본 비활성이며 자신의 고정 태스크만 재시도 없이 실행해야 합니다."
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
