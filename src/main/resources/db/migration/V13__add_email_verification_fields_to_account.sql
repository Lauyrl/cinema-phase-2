ALTER TABLE account
ADD COLUMN email_verified BOOLEAN NOT NULL DEFAULT FALSE,
ADD COLUMN verification_token_hash VARCHAR(64),
ADD COLUMN verification_token_expires_at TIMESTAMP WITH TIME ZONE;
