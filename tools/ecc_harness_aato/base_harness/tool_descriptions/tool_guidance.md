# Tool Guidance
- Minimize LLM turns: when consecutive actions target visible elements on the current screen (e.g. tap a button and scroll a list, tap a field and type, or two-step source-then-destination moves on a grid/board), execute them in ONE chained `sh` command ending with `--snap` (e.g. `phone tap @eFrom && phone wait 200 && phone tap @eTo && phone wait 1200 --snap`).
- `phone` and `data` are shell functions in the active `sh` session (not standalone binaries on `$PATH`); invoke them directly in `sh` commands or source scripts with `. /memory/scratch/helper.sh`, never `sh helper.sh`.
- For pure-Canvas or unlabeled visual targets with no matching `@eN` element, take ONE `phone screenshot`, then tap with normalized `0..1000` coords plus `--snap` (`phone tap x y --snap`).
- Once `--snap` confirms all requested actions succeeded, call `done(title, body)` immediately without extra verification calls.
