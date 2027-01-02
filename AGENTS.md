# AGENTS.md: webjars-file-service

## Agent tooling

- Follow the `zen-of-projects` Skill (extract with `./sbta extractSkillsJars` into the gitignored `.kiro/skills/`); this file records only project-specific facts and exceptions. Read the relevant Skills there before working.
- For Scala 3 and ZIO code (writing or reviewing it), follow `zen-of-scala`.
- For design, domain modeling, effects and testing strategy, follow `zen-of-james`.
- MCP server `sbta` (this build's `./sbta --mcp`, configured in `.mcp.json` and `.kiro/settings/mcp.json`, approved in `.claude/settings.json`): use it for all sbt work: `compile`, `test` (`full` for all), `run`, `check` after editing Scala 3 sources, `glob-search` / `inspect` / `symbol-location` for symbols, `sbt-task` for any other command. Its tools are deferred in Claude Code: load them with ToolSearch (search `sbta`). If it's unavailable, say so and use `./sbta <command>`. Logs: `project/target/sbta/mcp.log`.
- Maintenance routine: `.factory/MAINTENANCE.md` (weekly), following the `zen-of-projects` Skill.

## Build, Test & Dev Workflow

- Use the MCP server `sbta` (this build's `./sbta --mcp`) for all sbt work: build, test and run
  with `compile`, `test` (`tests` for specific classes, `full` for all), `run`, `clean` and
  `publish-local`; inspect the build with `projects`, `test-names`, `main-classes`, `dependencies` and
  `show`. Use `sbt-task` for any other command (e.g. `reload`) and `list-tasks` to find tasks. Don't run
  `sbt` or `./sbta` in a shell while the MCP tools are available; if the server is unavailable, say so and
  fall back to `./sbta <command>`.
- After editing Scala 3 sources, check them with `check` (pass the edited files: a fast type check
  without compiling; `"scope":"module"` after changing an API), then run `compile` and `test` before
  declaring the work done.
- For Scala symbols use `glob-search` (find or list), `inspect` (members and signatures) and
  `symbol-location` (source location) rather than text search or guessing APIs. JavaDoc/ScalaDoc
  lookups are the proxied javadocs.dev tools of the same server.

## Storage and development

- Webjar files are stored in S3 (`ObjectStore` / `WebJarStore`). On a miss the GAV takes one of 64 upload slots (all busy → 503 + `Retry-After`); its jar is downloaded to local staging (`StagedJar`), served from there while every webjar file, a `filelists/<g>/<a>/<v>.txt` list and a small `manifests/<g>/<a>/<v>.json` marker (written last) are uploaded, then deleted; afterwards the GAV is served from S3. Whole objects held in memory (upload bytes, manifests, file lists) reserve their size from a 96 MB budget; manifests in the original format (embedded file list) are rewritten small on first read, two at a time.
- A stored GAV's first missing-file GET loads its file list into `FileLists` (LRU, 32 MB, lists over 8 MB not cached); later misses for that GAV are answered with no S3 GET. Junk paths relayed by jsDelivr (e.g. `getbase/2.8.2/dist/index.php/story-…`) were a large share of the S3 GETs in Dec 2026. A 404 for a file missing from a known webjar has `Cache-Control: public, max-age=86400`; a 404 for an unknown GAV stays uncached.
- New uploads are capped at `MAX_UPLOADS_PER_HOUR` (config var, default 600) per rolling hour; past that a miss is a 503 + `Retry-After` and logs `webjar_upload_rate_limited`. Request log lines (including the forked upload's) carry `request_id` (Heroku's `X-Request-ID`), `client_ip` and `client_user_agent`.
- Logs are one JSON object per line (`AppLogging`), levels INFO and up. heroku-ops alerts on `ERROR` lines, so the level of a failure comes from `FailureLog`: `WARN` for trouble elsewhere that passes by itself (S3 500/503, lost connections, Maven Central 429/403/5xx; the client gets a 503), `ERROR` with the cause for what needs a fix (a refused S3 key, a stored webjar without its file list, a full disk, a defect; the client gets an uncached 500). Only a webjar or file that doesn't exist is a 404: webjars.org takes a 404 from `/numfiles` as "no such webjar" and remembers it. Don't raise the runtime's unhandled-error level (`Runtime.setUnhandledErrorLogLevel`): it also logs typed failures that are handled after a join, such as each file of a failed upload.
- Production (`App`) requires `S3_BUCKET` and `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`; `AWS_REGION` defaults to `us-east-1`.
- `./sbta Test/run` starts `AppTest`: it uses real S3 when `S3_BUCKET` and `AWS_ACCESS_KEY_ID` are set, otherwise a Floci (`floci/floci:2.3.0`) container simulating S3. Docker is required for that and for `S3ObjectStoreSpec` / `WebJarStoreSpec`.
- S3 access is our own client (`S3ObjectStore` over zio-http, `SigV4` signing; no AWS SDK). Floci can't validate SigV4 (it ignores the secret and doesn't re-encode the path like S3), so signing is covered by `SigV4Spec` (AWS's documented example) and the real-S3 suite in `S3ObjectStoreSpec`, which runs only when `S3_INTEGRATION=true`, with the service's own bucket and key: `(eval "$(heroku config -a webjars-file-service --shell | grep -E '^(S3_BUCKET|AWS_)')"; export S3_BUCKET AWS_REGION AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY S3_INTEGRATION=true; ./sbta shutdown; ./sbta testFull)`. It writes small objects under `test/`, which the service never uses and a lifecycle rule expires after a day. The same variables make `./sbta Test/run` use the real bucket (the sbt daemon must restart to see them).
- AWS resources (bucket + IAM user) are defined in `infra/aws.pkl` (cloudformation-pkl and cfn-pkl-extras' `storage.privateBucket`); `infra/aws.yaml` is generated from it (`cd infra && pkl eval aws.pkl -f yaml -o aws.yaml`) and committed, and CI checks that it matches. CloudFormation Git sync deploys stack `webjars-file-service-prod` in us-east-1 from `main` when `infra/aws.yaml` or `infra/deploy-prod.yaml` changes, as the role `webjars-file-service-prod-deploy`. That role, Git sync and the user's permissions boundary `webjars-file-service-boundary` are in the `bootstrap` stack of jamesward/projects (`infra/bootstrap.pkl`), which only the owner deploys: a change here that needs another kind of resource or action needs that stack changed first. The access key is outside CloudFormation, so its secret is never in a stack: `infra/rotate-key.sh [--rotate]` sets `S3_BUCKET` and `AWS_REGION` on the Heroku app, and makes or replaces the key and sets `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` (which restarts it).

## Validation notes

- `AppSpec` fetches real webjars from Maven Central, so cloud sessions can see transient `429` failures ("could not be fetched from Maven Central: 429"); re-run `testFull` (up to 3 times) before treating them as a regression. Start Docker first (see `zen-of-projects`, "Docker for tests").
