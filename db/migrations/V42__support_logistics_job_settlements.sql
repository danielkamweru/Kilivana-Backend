-- Logistics jobs replaced shipments as the delivery unit.  The application
-- already writes logistics_job_id, so legacy shipment references must be
-- optional for both settlement and delivery-OTP records.
ALTER TABLE public.settlements
    ALTER COLUMN shipment_id DROP NOT NULL;

ALTER TABLE public.delivery_otp_verifications
    ALTER COLUMN shipment_id DROP NOT NULL;
