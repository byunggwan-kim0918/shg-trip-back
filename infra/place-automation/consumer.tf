# 현재판과 복구판을 객체별 VersionId로 한정한다. 빈 설정은 권한을 만들지 않는다.
variable "catalog_read_pins" {
  type = list(object({
    country = string
    sha256  = string
    version = string
  }))
  default = []
  validation {
    condition = alltrue([for pin in var.catalog_read_pins :
      can(regex("^[A-Z]{2}$", pin.country)) && can(regex("^[0-9a-f]{64}$", pin.sha256)) &&
      can(regex("^[A-Za-z0-9._~+/=-]+$", pin.version)) && length(pin.version) <= 1024 && pin.version != "null"
    ])
    error_message = "승인된 국가·파일 해시·객체 버전이 필요합니다."
  }
}
resource "aws_iam_role_policy" "catalog_consumption" {
  count = length(var.catalog_read_pins) > 0 ? 1 : 0
  name  = "shgtrip-place-catalog-version-read"
  role  = "shgtrip-app-task-role"
  policy = jsonencode({
    Version = "2012-10-17", Statement = concat([for pin in var.catalog_read_pins : {
      Effect    = "Allow", Action = "s3:GetObjectVersion"
      Resource  = "${local.data_bucket_arn}/catalog/releases/${pin.country}/${pin.sha256}/${lower(pin.country)}.parquet"
      Condition = { StringEquals = { "s3:VersionId" = pin.version } }
      }], [{
      Effect = "Deny", Action = ["s3:PutObject", "s3:DeleteObject", "s3:DeleteObjectVersion"]
      Resource = distinct([for pin in var.catalog_read_pins :
        "${local.data_bucket_arn}/catalog/releases/${pin.country}/${pin.sha256}/${lower(pin.country)}.parquet"
      ])
    }])
  })
}
