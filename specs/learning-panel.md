# The learning in a person's hands (2026-12-29)

`scripts/learn.sc` reads what went wrong, has the model write lessons, measures them. Until now by a command alone;
now from a panel too: the desktop app's Learning tab, okay-remote's Learn screen. Both ask the gateway, so what one
starts the other shows.

- `GET /admin/learn`: `available` (the script is found), `running` (a run's kind or null), `nightly`, `night` (the day
  it last ran by night), `runs`: of each kind its last `status` (running, done, failed, stopped, interrupted: the
  gateway went meanwhile), `started`, `finished`, `output` (what it printed; of a failure, why).
- `POST /admin/learn {"action"}`, answered `{"said"}` or `{"wrong"}`:
  - `report` (what went wrong in 16 days), `compose` (the model writes lessons, told at once), `measure`, `weed`
    (`--measure --retire`: those that did not help are withdrawn); `stop`. One run at a time.
  - `nightly {"on"}`: `weed`, then `compose`, once a day, from three o'clock on, when nobody has asked the model for ten
    minutes; by the gateway it was asked of (stable and next read the same file). Off until a person turns it on.
  - `teach {"rule"}`: a rule of the person's own, told to every agent; `tell {"id", "rule"}`: a lesson that was not told
    (a project's), when its words are still these.
- A request names a run of the list, never a command, a file or an argument. That any program on the machine may ask is
  no more than it could: a `global` lesson is told unasked since 2026-12-28 (`lessons_add` over MCP).
- State: `~/.okay-mlx/learn/` (`state.json`, `<kind>.out`, `<kind>.err`). The script: `OKAY_MLX_LEARN`, else the
  checkout's `scripts/learn.sc`, with scala-cli.
- Done when: `LearningSuite`; a run started in each panel is seen in the other; both withdraw a lesson.
