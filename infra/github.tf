# The GitHub side of the deploy, so it is not a setting someone has to remember. Needs a token that can administer the
# repository: GITHUB_TOKEN=$(gh auth token) terraform apply ...

provider "github" {
  owner = split("/", var.github_repository)[0]
}

locals {
  github_repository_name = split("/", var.github_repository)[1]
}

# Deploys run only from main. Without this, a branch with an edited deploy.yml could ask for the environment too.
resource "github_repository_environment" "demo" {
  repository  = local.github_repository_name
  environment = "demo"
  deployment_branch_policy {
    protected_branches     = false
    custom_branch_policies = true
  }
}

resource "github_repository_environment_deployment_policy" "main_only" {
  repository     = local.github_repository_name
  environment    = github_repository_environment.demo.environment
  branch_pattern = "main"
}

# By default GitHub's token names only the repository and the environment. This adds the workflow file and the branch it
# ran from, so AWS can insist on deploy.yml as it is on main (deploy-access.tf), not any workflow that names "demo".
resource "github_actions_repository_oidc_subject_claim_customization_template" "deploy" {
  repository         = local.github_repository_name
  use_default        = false
  include_claim_keys = ["repo", "context", "job_workflow_ref"]
}
