-- Adopted from flowcatalyst-go internal/migrate/sql/123_payload_edited_payload_ids.sql,
-- its Up statement for statement.
--
-- The audit event of a payload edit, platform:messaging:dispatch-job:payload-edited,
-- records the payload rows the edit replaced and made: previousPayloadId, the
-- msg_payloads row the job pointed at before the edit, left out when its
-- payload was the legacy payload column; payloadId, the row the edit gave the
-- job, left out when FC_PAYLOAD_TABLE_WRITES is off (the edit then writes the
-- payload column). Both are optional, so the data of an edit made by an older
-- Go instance still validates, and the version stays 1.0.
--
-- This port's seed has carried the schema with both ids from the start, and
-- the seeder attaches it to the code when the code is missing. So this changes
-- something only on a database a Go seed wrote before Go 123, whose 1.0 is the
-- schema without them; the seeder never replaces an attached 1.0, so it is
-- replaced here, only while it is still exactly what that seed wrote (V27's
-- rule): a schema someone changed is theirs and is left alone. On a database
-- only this port has seeded it changes nothing. Idempotent, and the same
-- statement as Go's 123, so either may run first. Flyway has no Down.
UPDATE msg_event_type_spec_versions sv
   SET schema_content = '{"$schema":"http://json-schema.org/draft-07/schema#","additionalProperties":false,"properties":{"contentType":{"type":"string"},"dispatchJobId":{"type":"string"},"payloadId":{"type":["string","null"]},"previousContentType":{"type":"string"},"previousPayloadId":{"type":["string","null"]},"previousSha256":{"type":"string"},"previousSize":{"minimum":0,"type":"integer"},"sha256":{"type":"string"},"size":{"minimum":0,"type":"integer"},"status":{"type":"string"}},"required":["dispatchJobId","status","previousSize","previousSha256","size","sha256","contentType","previousContentType"],"type":"object"}'::jsonb,
       updated_at = NOW()
  FROM msg_event_types et
 WHERE et.id = sv.event_type_id
   AND et.code = 'platform:messaging:dispatch-job:payload-edited'
   AND sv.version = '1.0'
   AND sv.schema_content::jsonb = '{"$schema":"http://json-schema.org/draft-07/schema#","additionalProperties":false,"properties":{"contentType":{"type":"string"},"dispatchJobId":{"type":"string"},"previousContentType":{"type":"string"},"previousSha256":{"type":"string"},"previousSize":{"minimum":0,"type":"integer"},"sha256":{"type":"string"},"size":{"minimum":0,"type":"integer"},"status":{"type":"string"}},"required":["dispatchJobId","status","previousSize","previousSha256","size","sha256","contentType","previousContentType"],"type":"object"}'::jsonb;
