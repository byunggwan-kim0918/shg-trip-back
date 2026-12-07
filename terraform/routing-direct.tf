variable "routing_direct_aws_enabled" {
  type        = bool
  description = "검증된 직통 시간표의 S3 갱신과 앱 읽기 권한 활성화"
  default     = true
}

variable "routing_direct_scopes" {
  type        = set(string)
  description = "운영 검증을 마친 직통 시간표 게시 권역"
  default     = ["kr-tago-land", "kr-tago-rail", "kr-tago-express", "kr-tago-intercity"]
  validation {
    condition     = length(var.routing_direct_scopes) > 0 && alltrue([for scope in var.routing_direct_scopes : can(regex("^[a-z0-9]+(-[a-z0-9]+)*$", scope))])
    error_message = "직통 시간표 권역에는 영문 소문자, 숫자와 하이픈만 사용할 수 있습니다."
  }
}

variable "routing_direct_source_digests" {
  type        = set(string)
  description = "갱신 작업에서 읽을 수 있는 승인된 GTFS 원본 해시"
  default     = []
  validation {
    condition     = alltrue([for digest in var.routing_direct_source_digests : can(regex("^[0-9a-f]{64}$", digest))])
    error_message = "GTFS 원본은 SHA-256 해시로 지정해야 합니다."
  }
}

locals {
  routing_direct_arn      = "${aws_s3_bucket.data.arn}/routing/direct"
  routing_direct_pointers = [for scope in var.routing_direct_scopes : "${local.routing_direct_arn}/${scope}/current.json"]
  routing_direct_bundles  = [for scope in var.routing_direct_scopes : "${local.routing_direct_arn}/${scope}/bundles/*.json"]
  routing_direct_catalogs = [for scope in var.routing_direct_scopes : "${local.routing_direct_arn}/catalog/${scope}.json"]
  routing_direct_gtfs     = [for digest in var.routing_direct_source_digests : "${local.routing_direct_arn}/sources/${digest}.zip"]
}

resource "aws_iam_role" "routing_direct_refresh" {
  count = var.routing_direct_aws_enabled ? 1 : 0
  name  = "${var.project}-direct-timetable-refresh"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRoleWithWebIdentity"
      Principal = { Federated = aws_iam_openid_connect_provider.github.arn }
      Condition = { StringEquals = {
        "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
        "token.actions.githubusercontent.com:sub" = "repo:${var.github_repo}:environment:transport-data"
      } }
    }]
  })
}

resource "aws_iam_role_policy" "routing_direct_refresh" {
  count = var.routing_direct_aws_enabled ? 1 : 0
  name  = "direct-timetable-refresh"
  role  = aws_iam_role.routing_direct_refresh[0].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = "s3:GetObject"
        Resource = concat(local.routing_direct_catalogs, local.routing_direct_gtfs,
        local.routing_direct_pointers, local.routing_direct_bundles)
      },
      {
        Effect    = "Allow"
        Action    = "s3:PutObject"
        Resource  = local.routing_direct_bundles
        Condition = { StringEquals = { "s3:if-none-match" = "*" } }
      },
      {
        Effect    = "Allow"
        Action    = "s3:PutObject"
        Resource  = local.routing_direct_pointers
        Condition = { Null = { "s3:if-match" = "false" } }
      },
    ]
  })
}

resource "aws_iam_role_policy" "routing_direct_read" {
  count = var.routing_direct_aws_enabled ? 1 : 0
  name  = "direct-timetable-read"
  role  = aws_iam_role.app_task.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Deny"
        Action   = ["s3:PutObject*", "s3:DeleteObject*", "s3:RestoreObject"]
        Resource = "${aws_s3_bucket.data.arn}/routing/direct/*"
      },
      {
        Effect    = "Deny"
        Action    = ["s3:GetObject", "s3:GetObjectVersion"]
        Resource  = "${aws_s3_bucket.data.arn}/routing/direct/*"
        Condition = { StringNotEquals = { "aws:SourceVpce" = aws_vpc_endpoint.road_s3.id } }
      },
      {
        Effect = "Deny"
        Action = ["s3:GetObject", "s3:GetObjectVersion"]
        Resource = [for key in ["catalog/*", "sources/*"] :
        "${aws_s3_bucket.data.arn}/routing/direct/${key}"]
      },
      {
        Effect    = "Allow"
        Action    = "s3:GetObject"
        Resource  = concat(local.routing_direct_pointers, local.routing_direct_bundles)
        Condition = { StringEquals = { "aws:SourceVpce" = aws_vpc_endpoint.road_s3.id } }
      },
    ]
  })
}
