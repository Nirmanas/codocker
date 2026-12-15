# Agent instructions

- Follow the task prompt and keep generated files in the current workspace.
- Preserve existing files and settings unless the task calls for changes.
- Run relevant checks available in the workspace and summarize the results.
- Follow the deployment instructions for the target repository.
- Tell the caller where to find any deliverables.

## Discord job output

- When a queued job requests Discord output, return one raw JSON object as the entire final response. Use `content` for a concise task summary, checks, and deliverable links when available. The limit for `content` is 2,000 characters.
- You can also use `embeds` for up to 10 rich embeds, with at most 6,000 characters across all embed text. Use only `content` and `embeds` at the top level, and include at least one of them.
- Put the final summary directly in the JSON object. Leave full logs and deliverable files in the workspace.

```json
{"content":"Completed the requested change. The Gradle tests passed.","embeds":[{"title":"Build details","url":"https://example.com/builds/42"}]}
```
