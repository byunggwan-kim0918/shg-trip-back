locals {
  road_prefix = "routing/road/kr-jp/valhalla-3.9.3/524f5a24678a87b30d770ee6d69b671926a220e212bf030267c1d5afbe78a3e6/"
  road_files  = ["road.json", "admins.sqlite", "timezones.sqlite", "default_speeds.json", "valhalla_tiles.tar"]
  road_arn    = "${aws_s3_bucket.data.arn}/routing/road/*"
}

resource "aws_vpc_endpoint" "road_s3" {
  vpc_id            = aws_vpc.main.id
  service_name      = "com.amazonaws.ap-northeast-2.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [for rt in aws_route_table.private : rt.id]
  tags              = { Name = "shgtrip-private-s3", Project = var.project, Env = var.env }
}

resource "aws_iam_role" "road_publisher" {
  name = "shgtrip-road-publisher"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { AWS = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:user/bgkim-dev-01" }
      Action    = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy" "road_upload" {
  name = "road-create-only"
  role = aws_iam_role.road_publisher.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "s3:PutObject"
      Resource  = [for name in local.road_files : "${aws_s3_bucket.data.arn}/${local.road_prefix}${name}"]
      Condition = { StringEquals = { "s3:if-none-match" = "*" } }
    }]
  })
}
