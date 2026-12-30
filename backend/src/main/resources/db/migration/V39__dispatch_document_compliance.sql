ALTER TABLE organizations
 ADD COLUMN dispatch_expired_documents text NOT NULL DEFAULT 'OFF'
    CHECK (dispatch_expired_documents IN ('OFF','WARN','BLOCK')),
 ADD COLUMN dispatch_unknown_documents text NOT NULL DEFAULT 'OFF'
    CHECK (dispatch_unknown_documents IN ('OFF','WARN','BLOCK'));
