#!/usr/bin/env bash
# Gives the service on Heroku the access key of webjars-file-service-prod's IAM user, with the bucket's name and region. CloudFormation
# Git sync deploys the stack (infra/deploy-prod.yaml); its access key isn't in the stack, so that its secret never is either.
#
#   infra/rotate-key.sh            # sets S3_BUCKET and AWS_REGION, and makes a key if the app has none of the user's
#   infra/rotate-key.sh --rotate   # also replaces the key (Heroku restarts the app)
#
# Needs the AWS CLI (override with AWS="nix run nixpkgs#awscli2 --") and the Heroku CLI.
set -euo pipefail

rotate="${1:-}"
[[ -z "$rotate" || "$rotate" == "--rotate" ]] || { echo "usage: rotate-key.sh [--rotate]" >&2; exit 2; }

stack=webjars-file-service-prod
heroku_app="${HEROKU_APP:-webjars-file-service}"
read -r -a aws <<< "${AWS:-aws}"
aws() { command "${aws[@]}" --region us-east-1 "$@"; }  # `command`: not this function again when AWS is just `aws`

output() {
  aws cloudformation describe-stacks --stack-name "$stack" \
    --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text
}
bucket="$(output BucketName)"
user="$(output UserName)"
bucket_region="$(output Region)"

current_key="$(heroku config:get AWS_ACCESS_KEY_ID -a "$heroku_app")"
user_keys="$(aws iam list-access-keys --user-name "$user" --query 'AccessKeyMetadata[].AccessKeyId' --output text)"
key_is_users=false
for k in $user_keys; do [[ "$k" == "$current_key" ]] && key_is_users=true; done

if $key_is_users && [[ -z "$rotate" ]]; then
  heroku config:set -a "$heroku_app" S3_BUCKET="$bucket" AWS_REGION="$bucket_region" > /dev/null
  echo "$stack: bucket=$bucket user=$user; kept access key $current_key"
  exit 0
fi

# IAM allows two keys per user: drop any the app isn't using first.
for k in $user_keys; do
  [[ "$k" == "$current_key" ]] || aws iam delete-access-key --user-name "$user" --access-key-id "$k"
done
read -r new_key new_secret < <(aws iam create-access-key --user-name "$user" \
  --query 'AccessKey.[AccessKeyId,SecretAccessKey]' --output text)
# Switch the app before deleting its old key so it never holds a dead one.
heroku config:set -a "$heroku_app" S3_BUCKET="$bucket" AWS_REGION="$bucket_region" \
  AWS_ACCESS_KEY_ID="$new_key" AWS_SECRET_ACCESS_KEY="$new_secret" > /dev/null
if $key_is_users; then
  aws iam delete-access-key --user-name "$user" --access-key-id "$current_key"
fi
echo "$stack: bucket=$bucket user=$user; new access key $new_key"
