-- V40: Remove the legacy transaction_fee column from platform_settings.
-- platformFeeValue / platformFeeType / platformFeeChargedTo are the single
-- source of truth for the platform commission going forward.
-- Run this once against any database that was created before this change.

ALTER TABLE platform_settings DROP COLUMN IF EXISTS transaction_fee;
