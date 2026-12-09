#!/usr/bin/env bash
# analyze-session.sh — analyze a session's history, extract lessons, propose them
# Usage: ./analyze-session.sh <session-file> [--auto]
#   <session-file>: path to a JSON file with the session's messages
#   --auto: automatically save approved lessons (without asking)

set -euo pipefail

SESSION_FILE="${1:-}"
AUTO_SAVE="${2:-}"

if [[ -z "$SESSION_FILE" ]]; then
  echo "Usage: $0 <session-file> [--auto]"
  echo "  <session-file>: path to a JSON file with the session's messages"
  echo "  --auto: automatically save approved lessons (without asking)"
  exit 1
fi

if [[ ! -f "$SESSION_FILE" ]]; then
  echo "Error: file not found: $SESSION_FILE"
  exit 1
fi

GATEWAY_URL="${OKAY_MLX_GATEWAY:-http://127.0.0.1:8090}"

echo "Analyzing session: $SESSION_FILE"
echo "Gateway: $GATEWAY_URL"
echo ""

# Step 1: Extract signals (without LLM)
echo "Step 1: Extracting signals..."

# Count signals directly from the session file
USER_CORRECTIONS=$(jq '[.messages[] | select(.role == "user")] | length' "$SESSION_FILE")
TOOL_ERRORS=$(jq '[.messages[] | select(.role == "tool_result") | select(.is_error == true or .exit_code != 0)] | length' "$SESSION_FILE")

echo "  User messages: $USER_CORRECTIONS"
echo "  Tool errors: $TOOL_ERRORS"
echo ""

# Step 2: Build shortlist (fragments where things went wrong)
echo "Step 2: Building shortlist..."

# For now, just take the first 5 user messages as potential lessons
# (In a real implementation, this would be smarter: find spots where errors happened)
SHORTLIST=$(jq '[.messages[] | select(.role == "user")] | .[0:5]' "$SESSION_FILE")

echo "  Shortlist: 5 fragments"
echo ""

# Step 3: ONE LLM call to extract lessons
echo "Step 3: Extracting lessons with LLM..."

# Get the loaded model from the gateway
LOADED_MODEL=$(curl -s "$GATEWAY_URL/admin/status" | jq -r '.loaded.model // "mlx-community/Qwen3.5-4B-MLX-4bit"')

PROMPT=$(cat <<EOF
You are analyzing a coding session's history. The fragments below are places where the agent made mistakes, the user
corrected it, or a solution was found after several failures. For each fragment, extract a GENERAL lesson: a rule that
would help in future sessions.

Format each lesson as JSON:
{
  "rule": "a short imperative",
  "scope": "project" or "global",
  "signals": ["user_correction", "tool_error", ...],
  "confidence": 0.0-1.0
}

Fragments:
$SHORTLIST

Return a JSON array of lessons. Only include lessons that are generalizable, not specific to this one task.
EOF
)

# Call the gateway's ask endpoint
PROMPT_JSON=$(echo "$PROMPT" | jq -Rs .)
RESPONSE=$(curl -s -X POST "$GATEWAY_URL/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -d "{
    \"model\": \"$LOADED_MODEL\",
    \"messages\": [{\"role\": \"user\", \"content\": $PROMPT_JSON}],
    \"max_tokens\": 1000,
    \"temperature\": 0.3
  }" | jq -r '.choices[0].message.content' 2>/dev/null || echo "[]")

# Extract JSON from the response (it might be in markdown blocks)
LESSONS=$(echo "$RESPONSE" | sed -n '/```json/,/```/p' | sed '1d;$d' | jq '.' 2>/dev/null || echo "$RESPONSE" | jq '.' 2>/dev/null || echo "[]")

echo "  Lessons extracted:"
echo "$LESSONS" | jq -r '.[] | "  - \(.rule) (confidence: \(.confidence))"' 2>/dev/null || echo "  (parse error)"
echo ""

# Step 4: Show lessons and ask for approval
if [[ "$AUTO_SAVE" == "--auto" ]]; then
  echo "Step 4: Auto-saving lessons..."
  echo "$LESSONS" | jq -c '.[]' 2>/dev/null | while read -r lesson; do
    RULE=$(echo "$lesson" | jq -r '.rule')
    SCOPE=$(echo "$lesson" | jq -r '.scope')
    SIGNALS=$(echo "$lesson" | jq -r '.signals | join(",")')
    CONFIDENCE=$(echo "$lesson" | jq -r '.confidence')
    
    echo "  Saving: $RULE"
    curl -s -X POST "$GATEWAY_URL/admin/lessons" \
      -H "Content-Type: application/json" \
      -d "{
        \"action\": \"add\",
        \"rule\": \"$RULE\",
        \"scope\": \"$SCOPE\",
        \"signals\": [$SIGNALS],
        \"source\": {\"session\": \"$(basename "$SESSION_FILE")\", \"auto\": true}
      }" > /dev/null
  done
  echo "  Done."
else
  echo "Step 4: Review lessons:"
  echo "$LESSONS" | jq -r '.[] | "\nRule: \(.rule)\nScope: \(.scope)\nSignals: \(.signals | join(", "))\nConfidence: \(.confidence)\nSave? [y/N]"' 2>/dev/null || echo "  (parse error)"
  
  read -p "Save all lessons? [y/N] " -n 1 -r
  echo
  if [[ $REPLY =~ ^[Yy]$ ]]; then
    echo "$LESSONS" | jq -c '.[]' 2>/dev/null | while read -r lesson; do
      RULE=$(echo "$lesson" | jq -r '.rule')
      SCOPE=$(echo "$lesson" | jq -r '.scope')
      SIGNALS=$(echo "$lesson" | jq -r '.signals | join(",")')
      
      curl -s -X POST "$GATEWAY_URL/admin/lessons" \
        -H "Content-Type: application/json" \
        -d "{
          \"action\": \"add\",
          \"rule\": \"$RULE\",
          \"scope\": \"$SCOPE\",
          \"signals\": [$SIGNALS],
          \"source\": {\"session\": \"$(basename "$SESSION_FILE")\"}
        }" > /dev/null
    done
    echo "Saved."
  else
    echo "Skipped."
  fi
fi

echo ""
echo "Done. View lessons: curl $GATEWAY_URL/admin/lessons | jq ."