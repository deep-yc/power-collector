MERGE INTO point (code, type, func, addr, raw_type, qty, scale_k, offset_b, deadband, unit) KEY(code) VALUES
('Ua',       'YC', 3, 0, 'u16', 1, 0.1,   0, NULL, 'V'),
('Ia',       'YC', 3, 1, 'u16', 1, 0.1,   0, NULL, 'A'),
('P',        'YC', 3, 2, 'u16', 1, 0.001, 0, NULL, 'kW'),
('SOC',      'YC', 3, 3, 'u16', 1, 1,     0, NULL, '%'),
('Breaker1', 'YX', 2, 0, 'dpi', 2, 1,     0, NULL, ''),
-- 储能站遥测（HR100 起，避开压测窗口 0~99）
('PcsPset',  'YC', 3, 100, 's16', 1, 1,   0, 20,   'kW'),
('PcsP',     'YC', 3, 101, 's16', 1, 1,   0, 5,    'kW'),
('PcsState', 'YC', 3, 102, 'u16', 1, 1,   0, NULL, ''),
('PcsFault', 'YC', 3, 103, 'u16', 1, 1,   0, NULL, ''),
('LoadP',    'YC', 3, 104, 'u16', 1, 1,   0, NULL, 'kW'),
('GridP',    'YC', 3, 105, 's16', 1, 1,   0, 5,    'kW'),
('SOH',      'YC', 3, 106, 'u16', 1, 1,   0, NULL, '%'),
('CellTmax', 'YC', 3, 107, 's16', 1, 0.1, 0, NULL, '℃'),
('CellVmin', 'YC', 3, 108, 'u16', 1, 1,   0, NULL, 'mV'),
-- 遥调点：func=16 表示由 FC16 整块写入，采集侧不轮询
('SetP',     'YT', 16, 200, 's16', 1, 1,  0, NULL, 'kW'),
('SetQ',     'YT', 16, 201, 's16', 1, 1,  0, NULL, 'kvar'),
('Cmd',      'YT', 16, 202, 'u16', 1, 1,  0, NULL, '');

MERGE INTO alarm_rule (id, code, op, t1, t2, duration_ms, level, message, enabled) KEY(id) VALUES
(1, 'Ua',       'OUT', 198, 235, 3000, 'MAJOR',   '电压越限',   TRUE),
(2, 'Ia',       'GT',  20,  NULL, 3000, 'MAJOR',   '电流越限',   TRUE),
(3, 'P',        'GT',  40,  NULL, 5000, 'MAJOR',   '有功越限',   TRUE),
(4, 'SOC',      'LT',  20,  NULL, 5000, 'WARNING', 'SOC 偏低',   TRUE),
(5, 'PcsFault', 'GT',  0,   NULL, 1000, 'MAJOR',   'PCS 故障',   TRUE),
(6, 'CellTmax', 'GT',  45,  NULL, 5000, 'WARNING', '电芯温度高', TRUE);
