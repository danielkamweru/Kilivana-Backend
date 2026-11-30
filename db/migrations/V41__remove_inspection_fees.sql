-- Inspection fees are not collected or allocated by the application.
-- Remove the obsolete configuration and settlement columns from existing databases.
ALTER TABLE public.platform_settings
    DROP COLUMN IF EXISTS inspection_fee;

ALTER TABLE public.settlements
    DROP COLUMN IF EXISTS inspection_fee;
