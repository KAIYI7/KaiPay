-- Eight synthetic merchants, each with one customer and one user. Only for the disposable load-test database.
CREATE EXTENSION IF NOT EXISTS pgcrypto;

INSERT INTO merchants (id, name, api_key_hash, status)
SELECT ('10ad0000-0000-4000-8000-00000000000' || n)::uuid, 'Load merchant ' || n, 'load-' || n, 'ACTIVE' FROM generate_series(1, 8) n;
INSERT INTO customers (id, merchant_id, email, full_name)
SELECT ('10ad0000-0000-4000-9000-00000000000' || n)::uuid, ('10ad0000-0000-4000-8000-00000000000' || n)::uuid,
       'load-' || n || '@example.test', 'Load customer ' || n FROM generate_series(1, 8) n;
-- The same password hash cost as the application uses.
INSERT INTO demo_users (id, username, password_hash, role, enabled)
SELECT ('10ad0000-0000-4000-a000-00000000000' || n)::uuid, 'load-' || n, crypt(:'password', gen_salt('bf', 12)), 'MERCHANT', TRUE
  FROM generate_series(1, 8) n;
INSERT INTO demo_merchant_memberships (user_id, merchant_id)
SELECT ('10ad0000-0000-4000-a000-00000000000' || n)::uuid, ('10ad0000-0000-4000-8000-00000000000' || n)::uuid
  FROM generate_series(1, 8) n;
