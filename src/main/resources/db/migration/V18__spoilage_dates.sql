ALTER TABLE stock_operations ADD COLUMN effective_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE stock_operations ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE spoilage_date_corrections (
    id UUID PRIMARY KEY,
    operation_id UUID NOT NULL REFERENCES stock_operations(id),
    actor_id UUID NOT NULL REFERENCES staff_users(id),
    actor_name VARCHAR(120) NOT NULL,
    previous_date DATE NOT NULL,
    corrected_date DATE NOT NULL,
    reason VARCHAR(500) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    corrected_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT ck_spoilage_date_correction CHECK (
        corrected_date >= DATE '1970-01-01' AND previous_date <> corrected_date
    )
);
CREATE INDEX ix_spoilage_date_corrections_operation ON spoilage_date_corrections(operation_id, corrected_at, id);
