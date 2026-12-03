MERGE INTO point (code, type, func, addr, raw_type, qty, scale_k, offset_b, deadband, unit) KEY(code) VALUES
('Ua',       'YC', 3, 0, 'u16', 1, 0.1,   0, NULL, 'V'),
('Ia',       'YC', 3, 1, 'u16', 1, 0.1,   0, NULL, 'A'),
('P',        'YC', 3, 2, 'u16', 1, 0.001, 0, NULL, 'kW'),
('SOC',      'YC', 3, 3, 'u16', 1, 1,     0, NULL, '%'),
('Breaker1', 'YX', 2, 0, 'dpi', 2, 1,     0, NULL, '');

MERGE INTO alarm_rule (id, code, op, t1, t2, duration_ms, level, message, enabled) KEY(id) VALUES
(1, 'Ua',  'OUT', 198, 235,  3000, 'MAJOR',   '电压越限', TRUE),
(2, 'Ia',  'GT',  20,  NULL, 3000, 'MAJOR',   '电流越限', TRUE),
(3, 'P',   'GT',  40,  NULL, 5000, 'MAJOR',   '有功越限', TRUE),
(4, 'SOC', 'LT',  20,  NULL, 5000, 'WARNING', 'SOC 偏低', TRUE);
