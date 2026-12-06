# 승인 전 검토용. 활성화는 별도 변경이며 월간 파이프라인과 권한을 공유하지 않는다.
variable "phase6_report_targets" {
  type = map(object({
    workflow_arn       = string
    scheduler_role_arn = string
    version_id         = string
    sha256             = string
    schedule           = string
    policy_version_id  = string
    policy_sha256      = string
  }))
  default = {}
  validation {
    condition = alltrue([for k, v in var.phase6_report_targets :
      can(regex("^[A-Z]{2}$", k)) &&
      can(regex("^arn:aws:states:ap-northeast-2:136497099467:stateMachine:shgtrip-report-${lower(k)}$", v.workflow_arn)) &&
      can(regex("^arn:aws:iam::136497099467:role/shgtrip-report-scheduler-${lower(k)}$", v.scheduler_role_arn)) &&
      can(regex("^[0-9a-f]{64}$", v.policy_sha256)) && !contains(["", "null"], trimspace(v.policy_version_id)) &&
      can(regex("^[0-9a-f]{64}$", v.sha256)) && !contains(["", "null"], trimspace(v.version_id))
    ])
    error_message = "전용 report 대상과 승인된 입력 판이 필요합니다. 비활성 국가는 예약하지 않습니다."
  }
}
# 작업 정의에서 읽기 전용 설정으로 제공한다. 이벤트에서 실행 대상 목록을 받지 않는다.
locals {
  phase6_report_pins = {
    for code, target in var.phase6_report_targets : code => {
      sha256        = target.sha256
      policy_sha256 = target.policy_sha256
    }
  }
}

resource "aws_scheduler_schedule" "phase6_report" {
  for_each                     = var.phase6_report_targets
  depends_on                   = [aws_iam_role_policy.report_schedule]
  name                         = "shgtrip-report-${lower(each.key)}"
  state                        = "DISABLED"
  schedule_expression          = each.value.schedule
  schedule_expression_timezone = "Asia/Seoul"
  lifecycle {
    precondition {
      condition = try(
        contains(keys(var.phase6_runtime), each.key) &&
        jsondecode(file("${local.countries}/${each.key}.json")).country == each.key &&
        jsondecode(file("${local.countries}/${each.key}.json")).enabled == true &&
        jsondecode(file("${local.countries}/${each.key}.json")).build.sync_mode == "report", false
      )
      error_message = "활성 report 국가 설정과 예약 대상이 일치해야 합니다."
    }
  }
  flexible_time_window { mode = "OFF" }
  target {
    arn      = aws_sfn_state_machine.report[each.key].arn
    role_arn = aws_iam_role.report["scheduler-${each.key}"].arn
    input = jsonencode({
      country           = each.key
      mode              = "report"
      version_id        = each.value.version_id
      sha256            = each.value.sha256
      policy_version_id = each.value.policy_version_id
      policy_sha256     = each.value.policy_sha256
    })
    retry_policy { maximum_retry_attempts = 0 }
  }
}
