WITH normalized_names AS (
    SELECT id,
          split_part(full_name, ' ', 2) AS first_name,
          split_part(full_name, ' ', 1) AS last_name
    FROM customers
)
UPDATE customers
SET first_name = normalized_names.first_name,
    last_name = normalized_names.last_name
FROM normalized_names
WHERE customers.id = normalized_names.id;

ALTER TABLE customers
    ALTER COLUMN first_name SET NOT NULL,
    ALTER COLUMN last_name SET NOT NULL,
    ALTER COLUMN full_name DROP NOT NULL;