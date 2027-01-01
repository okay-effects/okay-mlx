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
