# An agent going round in a circle is told so

Some agents' talks end in a loop: the same read asked again and again, no word in between. On this machine one opencode
session of 184 made one call 252 times (2026-12-08); in a harness at temperature 0 half of 59 tasks ended so.

- Once 3 answers of tools in a row brought nothing new (the same call, the same answer as before; A-A-A and A-B-A-B
  alike), the answer carries a note: nothing is new, wait longer if you wait, else say what is missing and do another
  thing. An answer over 400 characters is replaced by the note: it stands above.
- A new call, a new answer or a person's message begins the count again. A call is never forbidden: waiting for a build
  asks the same on purpose.
- Of the messages alone (`Again`), each message's words by those before it: the prefix cache holds.
- For agents (`AbilityPort`: a request with tools). `plain/<model>` and `OKAY_MLX_AGAIN=0` have none of it.

Measured 2027-01-01 on Qwen4-35B, 14 recorded loops cut after the third such answer, out = within 4 steps a call not
made before, or the turn ended. Said before: built if it ends a third more of them at both temperatures.

| | as it is | with the note |
|---|---|---|
| temperature 0 | 2 of 14 | 13 of 14 |
| the model's own (1.0) | 10 of 14 | 14 of 14 |

Out of the loop is not yet a task solved. An earlier wording on 26 whole tasks at temperature 0: at the step limit 4
in place of 15, right at last 17 in place of 16, not shown to help.

## Thinking before each step (2027-01-02)

Qwen4 thinks only when a request asks (`enable_thinking` or a `reasoning_effort`), and opencode here never asks: none of
2787 Qwen4 answers in its sessions has reasoning. 14 programming tasks of okay-weft, each once with thinking and once
without, in a harness: temperature 0.6, `plain/` (so no note of `Again` in either), 40 steps at most, no mending after
the first "done", version 20270102-053928-962a862. Loop = 3 answers of tools in a row that brought nothing new.

| of 14 | without | with thinking |
|---|---|---|
| runs with a loop | 6 | 0 |
| at the step limit | 7 | 0 |
| right at first | 5 | 7 |
| steps | 418 | 278 |
| tokens written | 58k | 170k |
| the model's time (two at a time) | 118 min | 124 min |

- Said before: the cause of loops is shown if at most half as many runs loop: it is. Worth having if 3 more are right at
  first: 2 more (4 right only with thinking, 2 only without): NOT shown. One sample each.
- Not compared: thinking against `Again`, which agents' requests have on the gateway already.
- A limit on a thought must not throw it away. At 1500 tokens the plan of an edit was cut, dropped, and begun anew on
  the next step, six times in one task. Here: 4000, and a cut thought is handed to the next step (6 cuts in 278 steps).
- Before the run that counts, one had ended on an earlier build: ad0977c, thinking, wrong, no loop; the same came again.
