# ── 데이터 버킷 ───────────────────────────────────────────────────────────────
resource "aws_s3_bucket" "data" {
  bucket = "${var.project}-data-${data.aws_caller_identity.current.account_id}"

  tags = {
    Project = var.project
    Env     = var.env
  }
  lifecycle {
    prevent_destroy = true
  }
}

# S3 버킷 정책: ECS Task Role에 S3 접근 허용
resource "aws_s3_bucket_policy" "data" {
  bucket = aws_s3_bucket.data.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid    = "AllowECSTaskRoleS3Access"
        Effect = "Allow"
        Principal = {
          AWS = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/${aws_iam_role.app_task.name}"
        }
        Action = [
          "s3:GetObject",
          "s3:PutObject",
          "s3:DeleteObject",
          "s3:ListBucket"
        ]
        Resource = [
          aws_s3_bucket.data.arn,
          "${aws_s3_bucket.data.arn}/*"
        ]
      },
      {
        # CloudFront(OAC)만 이미지 객체 GET 허용 — 버킷은 비공개 유지
        Sid    = "AllowCloudFrontOACImageRead"
        Effect = "Allow"
        Principal = {
          Service = "cloudfront.amazonaws.com"
        }
        Action   = "s3:GetObject"
        Resource = "${aws_s3_bucket.data.arn}/images/places/*"
        Condition = {
          StringEquals = {
            "AWS:SourceArn" = aws_cloudfront_distribution.images.arn
          }
        }
      },
      {
        Sid       = "RoadNoDelete"
        Effect    = "Deny"
        Principal = "*"
        Action    = ["s3:DeleteObject", "s3:DeleteObjectVersion"]
        Resource  = local.road_arn
      },
      {
        Sid       = "RoadPublisherOnly"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:PutObject"
        Resource  = local.road_arn
        Condition = { ArnNotEquals = { "aws:PrincipalArn" = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:role/shgtrip-road-publisher" } }
      },
      {
        Sid       = "RoadCreateOnly"
        Effect    = "Deny"
        Principal = "*"
        Action    = "s3:PutObject"
        Resource  = local.road_arn
        Condition = { StringNotEquals = { "s3:if-none-match" = "*" } }
      },
      {
        Sid       = "RoadAppNoFloatingReads"
        Effect    = "Deny"
        Principal = { AWS = aws_iam_role.app_task.arn }
        Action    = "s3:GetObject"
        Resource  = local.road_arn
      }
    ]
  })
}

resource "aws_s3_bucket_versioning" "data" {
  bucket = aws_s3_bucket.data.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "data" {
  bucket = aws_s3_bucket.data.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_public_access_block" "data" {
  bucket                  = aws_s3_bucket.data.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# foursquare/ 하위 오래된 파티션 자동 정리 (6개월치만 보관)
resource "aws_s3_bucket_lifecycle_configuration" "data" {
  bucket = aws_s3_bucket.data.id

  rule {
    # 장소 교체의 복구 파일. 버전 관리 버킷이라 이전 버전까지 지워야 원문이 남지 않는다.
    id     = "place-release-backup-retention"
    status = "Enabled"

    filter {
      tag {
        key   = "retention"
        value = "release-backup"
      }
    }

    expiration {
      days = 30
    }

    noncurrent_version_expiration {
      noncurrent_days = 1
    }
  }

  rule {
    id     = "foursquare-retention"
    status = "Enabled"

    filter {
      prefix = "foursquare/"
    }

    expiration {
      days = 180
    }
  }

  dynamic "rule" {
    for_each = var.routing_direct_aws_enabled ? var.routing_direct_scopes : toset([])
    content {
      id     = "routing-${rule.value}-bundle-retention"
      status = "Enabled"

      filter {
        prefix = "routing/direct/${rule.value}/bundles/"
      }

      expiration {
        days = 35
      }

      noncurrent_version_expiration {
        noncurrent_days = 2
      }
    }
  }
}

# ── Terraform 상태 버킷 (최초 1회 수동 생성 후 import) ────────────────────────
# aws s3 mb s3://shgtrip-terraform-state-<ACCOUNT_ID> --region ap-northeast-2
# aws s3api put-bucket-versioning --bucket shgtrip-terraform-state-<ACCOUNT_ID> \
#   --versioning-configuration Status=Enabled
