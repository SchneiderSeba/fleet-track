ALTER TABLE fleets ADD COLUMN card_photo bytea, ADD COLUMN card_photo_revision uuid;
ALTER TABLE vehicles ADD COLUMN card_photo bytea, ADD COLUMN card_photo_revision uuid;
ALTER TABLE devices ADD COLUMN card_photo bytea, ADD COLUMN card_photo_revision uuid;
ALTER TABLE users ADD COLUMN card_photo bytea, ADD COLUMN card_photo_revision uuid;
