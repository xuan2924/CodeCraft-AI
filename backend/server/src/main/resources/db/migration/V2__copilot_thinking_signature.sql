-- Anthropic requires replayed thinking blocks to carry their original signature.
ALTER TABLE copilot_messages ADD COLUMN thinking_signature text;
