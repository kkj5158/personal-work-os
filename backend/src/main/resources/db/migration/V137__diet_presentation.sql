CREATE TABLE diet_presentation (
    owner_id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    name VARCHAR(100) NOT NULL DEFAULT '',
    motto VARCHAR(200) NOT NULL DEFAULT '',
    bio VARCHAR(4000) NOT NULL DEFAULT '',
    goals VARCHAR(4000) NOT NULL DEFAULT '',
    weights DOUBLE PRECISION[] NOT NULL DEFAULT ARRAY[110,100,90,80,70]::double precision[]
        CHECK (cardinality(weights) = 5),
    revision BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE diet_presentation_images (
    owner_id UUID NOT NULL REFERENCES diet_presentation(owner_id) ON DELETE CASCADE,
    slot SMALLINT NOT NULL CHECK (slot BETWEEN -1 AND 14),
    media_id UUID NOT NULL REFERENCES journal_media(id),
    PRIMARY KEY (owner_id, slot)
);
CREATE INDEX diet_presentation_image_refs ON diet_presentation_images(media_id);
ALTER TABLE diet_presentation ENABLE ROW LEVEL SECURITY;
ALTER TABLE diet_presentation_images ENABLE ROW LEVEL SECURITY;
