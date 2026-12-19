-- 002: centralized promotions. Apply once to the live database: wrangler d1 execute smartmanager-activation --remote --file=migrations/002_promotions.sql
ALTER TABLE customers ADD COLUMN country TEXT;
ALTER TABLE customers ADD COLUMN lang TEXT;
ALTER TABLE customers ADD COLUMN marketing_optin INTEGER NOT NULL DEFAULT 0;
ALTER TABLE payments ADD COLUMN list_price_minor INTEGER;
ALTER TABLE payments ADD COLUMN expected_minor INTEGER;
ALTER TABLE payments ADD COLUMN promotion_entitlement_id TEXT;

-- ------------------------------------------------------------------ centralized promotions (all SmartManager products)
CREATE TABLE IF NOT EXISTS promotions (
  id                TEXT PRIMARY KEY,
  name              TEXT NOT NULL,
  description       TEXT NOT NULL DEFAULT '',
  type              TEXT NOT NULL CHECK (type IN ('percentage','fixed','price')),
  value             INTEGER NOT NULL,   -- percentage: basis points (2000 = 20%); fixed: amount off in minor units; price: promotional price in minor units
  currency          TEXT,               -- required for fixed / price
  duration_hours    INTEGER NOT NULL,   -- how long each customer's offer lasts after allocation
  trigger           TEXT NOT NULL CHECK (trigger IN ('trial_activation','registration','email_verified','admin','campaign')),
  eligibility       TEXT NOT NULL CHECK (eligibility IN ('new','existing','all','segment')),
  segment           TEXT,
  start_at          INTEGER,            -- NULL = from creation
  end_at            INTEGER,            -- last moment new offers can be allocated; NULL = open ended
  countries         TEXT,               -- JSON array of ISO codes, NULL = all
  max_redemptions   INTEGER,
  status            TEXT NOT NULL CHECK (status IN ('draft','scheduled','active','paused','expired','archived')),
  created_by        TEXT NOT NULL,
  created_at        INTEGER NOT NULL,
  updated_at        INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS promotion_products (
  promotion_id TEXT NOT NULL REFERENCES promotions(id) ON DELETE CASCADE,
  product_id   TEXT NOT NULL REFERENCES products(id),
  plan_ids     TEXT,                    -- JSON array of plan ids, NULL = every plan of the product
  PRIMARY KEY (promotion_id, product_id)
);
CREATE TABLE IF NOT EXISTS business_activations (
  customer_id     TEXT NOT NULL REFERENCES customers(id),
  product_id      TEXT NOT NULL REFERENCES products(id),
  installation_id TEXT,
  activated_at    INTEGER NOT NULL,
  PRIMARY KEY (customer_id, product_id)
);
CREATE TABLE IF NOT EXISTS promotion_entitlements (
  id             TEXT PRIMARY KEY,
  customer_id    TEXT NOT NULL REFERENCES customers(id),
  promotion_id   TEXT NOT NULL REFERENCES promotions(id),
  product_id     TEXT NOT NULL REFERENCES products(id),
  type           TEXT NOT NULL,         -- copied from the promotion at allocation time: later edits never change a customer's offer
  value          INTEGER NOT NULL,
  currency       TEXT,
  plan_ids       TEXT,
  activated_at   INTEGER NOT NULL,      -- SERVER time: reinstalling or changing the phone clock cannot restart it
  expires_at     INTEGER NOT NULL,
  status         TEXT NOT NULL CHECK (status IN ('active','redeemed','expired','cancelled')),
  redeemed_at    INTEGER,
  payment_id     TEXT,
  reminders_sent TEXT NOT NULL DEFAULT '[]',
  UNIQUE (customer_id, promotion_id, product_id)
);
CREATE INDEX IF NOT EXISTS promo_ent_customer ON promotion_entitlements (customer_id, product_id, status);
CREATE INDEX IF NOT EXISTS promo_ent_expiry ON promotion_entitlements (status, expires_at);
CREATE TABLE IF NOT EXISTS promotion_redemptions (
  id                  TEXT PRIMARY KEY,
  entitlement_id      TEXT NOT NULL UNIQUE REFERENCES promotion_entitlements(id),
  customer_id         TEXT NOT NULL REFERENCES customers(id),
  promotion_id        TEXT NOT NULL REFERENCES promotions(id),
  product_id          TEXT NOT NULL REFERENCES products(id),
  plan_id             TEXT,
  payment_id          TEXT NOT NULL UNIQUE REFERENCES payments(id),
  provider            TEXT NOT NULL,
  provider_payment_id TEXT NOT NULL,
  regular_price_minor INTEGER NOT NULL,
  discount_minor      INTEGER NOT NULL,
  paid_minor          INTEGER NOT NULL,
  currency            TEXT NOT NULL,
  status              TEXT NOT NULL DEFAULT 'redeemed' CHECK (status IN ('redeemed','refunded')),
  redeemed_at         INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS promotion_checkouts (
  id               TEXT PRIMARY KEY,
  entitlement_id   TEXT NOT NULL REFERENCES promotion_entitlements(id),
  customer_id      TEXT NOT NULL,
  promotion_id     TEXT NOT NULL,
  product_id       TEXT NOT NULL,
  plan_id          TEXT NOT NULL,
  payment_id       TEXT NOT NULL UNIQUE,
  state            TEXT NOT NULL CHECK (state IN ('initiated','pending','succeeded','failed','expired')),
  regular_minor    INTEGER NOT NULL,
  discount_minor   INTEGER NOT NULL,
  expected_minor   INTEGER NOT NULL,
  currency         TEXT NOT NULL,
  discount_code    TEXT,
  discount_expires INTEGER,
  created_at       INTEGER NOT NULL,
  updated_at       INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS promo_checkout_ent ON promotion_checkouts (entitlement_id, plan_id);
