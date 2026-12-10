CREATE TABLE IF NOT EXISTS point (
  id        BIGINT AUTO_INCREMENT PRIMARY KEY,
  code      VARCHAR(32) NOT NULL UNIQUE,
  type      VARCHAR(4)  NOT NULL,          -- YC/YX/YK/YT
  func      INT         NOT NULL,          -- 3=HR 2=DI 1=Coil 4=IR
  addr      INT         NOT NULL,          -- 0 基
  raw_type  VARCHAR(16) NOT NULL,          -- u16/s16/u32/f32/dpi
  qty       INT         NOT NULL,          -- 语义固定：寄存器个数（f32=2）；位类型为位数
  scale_k   DOUBLE      DEFAULT 1,         -- k（工程值 = k*raw + b）
  offset_b  DOUBLE      DEFAULT 0,         -- b
  deadband  DOUBLE,                        -- 仅 YC 生效
  unit      VARCHAR(16)
);

CREATE TABLE IF NOT EXISTS measurement (
  ts      BIGINT      NOT NULL,
  code    VARCHAR(32) NOT NULL,
  raw     BIGINT,
  val     DOUBLE,
  quality INT         NOT NULL             -- 0=GOOD 1=STALE 2=BAD
);

CREATE INDEX IF NOT EXISTS idx_measurement_code_ts ON measurement(code, ts);

CREATE TABLE IF NOT EXISTS alarm_rule (
  id          BIGINT PRIMARY KEY,
  code        VARCHAR(32) NOT NULL,
  op          VARCHAR(8)  NOT NULL,      -- GT / LT / OUT
  t1          DOUBLE      NOT NULL,
  t2          DOUBLE,
  duration_ms INT         NOT NULL,
  level       VARCHAR(8)  NOT NULL,
  message     VARCHAR(128) NOT NULL,
  enabled     BOOLEAN     DEFAULT TRUE
);

CREATE TABLE IF NOT EXISTS alarm (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  code        VARCHAR(32) NOT NULL,
  rule_id     BIGINT      NOT NULL,
  level       VARCHAR(8)  NOT NULL,
  message     VARCHAR(128) NOT NULL,
  status      VARCHAR(16) NOT NULL,      -- ACTIVE / RECOVERED
  start_ts    BIGINT      NOT NULL,
  end_ts      BIGINT,
  trigger_val DOUBLE,
  peak_val    DOUBLE
);

-- 指令审计：每一次下发都留痕，含被护栏拒绝的那些
CREATE TABLE IF NOT EXISTS control_audit (
  id        BIGINT AUTO_INCREMENT PRIMARY KEY,
  ts        BIGINT      NOT NULL,
  source    VARCHAR(16) NOT NULL,        -- strategy / manual
  target_p  INT         NOT NULL,
  target_q  INT         NOT NULL,
  run       INT         NOT NULL,
  actual_p  INT,
  result    VARCHAR(16) NOT NULL,        -- VERIFIED / REJECTED / SKIPPED / ROLLED_BACK / FAILED
  reason    VARCHAR(256),
  cost_ms   INT
);
