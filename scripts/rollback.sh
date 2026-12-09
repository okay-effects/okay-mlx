#!/bin/bash
# The previous stable version back (scripts/channels.sh rollback).
exec "$(cd "$(dirname "$0")" && pwd)/channels.sh" rollback
