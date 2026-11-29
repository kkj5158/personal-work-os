CREATE TABLE diet_strategy_lines (
    owner_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
    id UUID NOT NULL,
    name VARCHAR(200) NOT NULL,
    color VARCHAR(7) NOT NULL CHECK (color ~ '^#[0-9a-fA-F]{6}$'),
    visible BOOLEAN NOT NULL,
    start_weight DOUBLE PRECISION NOT NULL CHECK (start_weight > 0 AND start_weight <= 1000000),
    end_weight DOUBLE PRECISION CHECK (end_weight > 0 AND end_weight <= 1000000),
    start_date DATE,
    end_date DATE,
    revision BIGINT NOT NULL CHECK (revision > 0),
    PRIMARY KEY (owner_id,id),
    CHECK ((start_date IS NULL AND end_date IS NULL AND end_weight IS NULL) OR
           (start_date IS NOT NULL AND end_date IS NOT NULL AND end_date > start_date AND end_weight IS NOT NULL))
);
ALTER TABLE diet_strategy_lines ENABLE ROW LEVEL SECURITY;
