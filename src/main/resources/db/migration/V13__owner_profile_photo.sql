-- One private, resized JPEG per business. Never part of inquiry photo analysis.
CREATE TABLE owner_profile_photo (
    owner_id bigint PRIMARY KEY REFERENCES owner (id) ON DELETE CASCADE,
    jpeg bytea NOT NULL CHECK (octet_length(jpeg) BETWEEN 1 AND 262144)
);
