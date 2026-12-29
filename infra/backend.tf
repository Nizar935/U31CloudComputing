terraform {
  backend "s3" {
    bucket       = "ug31-london-state-26dec-hhf0k1gxq9"
    key          = "london/ug31.tfstate"
    region       = "eu-west-2"
    encrypt      = true
    use_lockfile = true
  }
}