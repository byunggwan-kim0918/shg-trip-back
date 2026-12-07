variable "routing_direct_aws_enabled" {
  type        = bool
  description = "검증된 직통 시간표의 S3 갱신과 앱 읽기 권한 활성화"
  default     = false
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
        Resource = [for key in ["catalog/*.json", "sources/*.zip", "*/current.json", "*/bundles/*.json"] :
        "${aws_s3_bucket.data.arn}/routing/direct/${key}"]
      },
      {
        Effect    = "Allow"
        Action    = "s3:PutObject"
        Resource  = "${aws_s3_bucket.data.arn}/routing/direct/*/bundles/*.json"
        Condition = { StringEquals = { "s3:if-none-match" = "*" } }
      },
      {
        Effect    = "Allow"
        Action    = "s3:PutObject"
        Resource  = "${aws_s3_bucket.data.arn}/routing/direct/*/current.json"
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
    Statement = [{
      Effect = "Allow"
      Action = "s3:GetObject"
      Resource = [for key in ["*/current.json", "*/bundles/*.json"] :
      "${aws_s3_bucket.data.arn}/routing/direct/${key}"]
      Condition = { StringEquals = { "aws:SourceVpce" = aws_vpc_endpoint.road_s3.id } }
    }]
  })
}
