variable "bound_catalog_consumer" {
  type    = bool
  default = false
}
resource "aws_iam_role_policy" "catalog_consumption" {
  count = var.bound_catalog_consumer ? 1 : 0
  name  = "shgtrip-place-catalog-version-read"
  role  = "shgtrip-app-task-role"
  policy = jsonencode({
    Version = "2012-10-17", Statement = [{
      Effect = "Allow", Action = "s3:GetObjectVersion", Resource = "${local.data_bucket_arn}/catalog/releases/*"
    }]
  })
}
