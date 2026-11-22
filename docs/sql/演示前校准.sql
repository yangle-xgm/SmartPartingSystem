-- ============================================================
-- 答辩演示 · 开演前校准（幂等，可反复执行；演示完想再演一遍也跑它）
--
-- 做五件事，全部按「事实」算，不编数字：
--   1) 清掉今天已经演过的痕迹（订单 / 流水 / 分润 / 通知 / 占用的车位）
--   2) 把种子订单 100-103 复位成「今天进行中」，入场时间锚定到当前时刻之前
--      —— 这一步是必须的：昨天演完不做处理，补偿任务会在 24 小时后把这四单结算掉，
--         第二天看板就成了「今日入场 0 / 今日出场 4 / 收入 30」，和脚本完全对不上。
--   3) 软删 110 号历史脏单（2026-09-19 入场、从未出场、却标记已退款）
--   4) 把这四单占的车位标为占用（种子数据里它们是空闲态，与订单矛盾）
--   5) 按订单与流水事实重算「今日统计」，看板才有 4 / 0 / 0 / 25
--
-- 执行：
--   cd "D:/JAVA EE/SmartPartingSystem"
--   docker exec -i -e MYSQL_PWD=21491879 sp-mysql mysql -uroot --default-character-set=utf8mb4 \
--     smart_parking < docs/sql/演示前校准.sql
--
-- 期望输出（最后三段 SELECT）：
--   今日入场 4 / 今日出场 0 / 今日收入 0.00 / 当前在场 25 / 车位 87
--   待结算车辆：入场约 8 小时前，预计应付 15.00 元
-- ============================================================
SET NAMES utf8mb4;
-- 容器是 UTC，业务库里的时间是北京时间墙上时钟（JDBC 用 Asia/Shanghai 写入）。
-- 不显式设时区，NOW() 会比北京时间慢 8 小时：入场时间被算到"昨天"，
-- 看板今日数字直接错位，出场金额也会因为跨日切段而翻倍。
SET time_zone = '+08:00';
START TRANSACTION;

-- ---------- 1. 清掉今天已经演过的痕迹 ----------
DROP TEMPORARY TABLE IF EXISTS tmp_demo_order;
CREATE TEMPORARY TABLE tmp_demo_order AS
SELECT id, space_id
  FROM parking_order
 WHERE is_deleted = 0
   AND create_time >= CURDATE()
   AND id NOT BETWEEN 100 AND 110;

DELETE s FROM share_income s
  JOIN payment_record p ON p.id = s.payment_id
 WHERE p.create_time >= CURDATE();

DELETE FROM payment_record WHERE create_time >= CURDATE();

UPDATE parking_space ps
  JOIN tmp_demo_order d ON d.space_id = ps.id
   SET ps.status = 0, ps.update_time = NOW()
 WHERE ps.is_deleted = 0;

DELETE FROM notification WHERE create_time >= CURDATE();

DELETE FROM parking_order WHERE id IN (SELECT id FROM tmp_demo_order);

-- ---------- 2. 四张种子订单复位成「今天进行中」 ----------
-- 103 号 = 镜头③ 要结算的那辆（王五 湘A8M335），入场时间取「现在 - 8 小时 10 分」：
--   490 分钟 - 30 分钟免费 = 460 分钟 = 8 个计费单位 × 2 元 = 16 元 → 日封顶 15 元。
--   用相对时间而不是写死 11:45，是为了上午/下午答辩都能算出 15 元。
-- GREATEST 兜底：凌晨开演时避免入场时间落到昨天，否则「今日入场」会少 1、跨日还会切两段计费。
UPDATE parking_order
   SET status = 0, pay_status = 0, arrear_status = 0,
       exit_time = NULL, duration = NULL, amount = NULL, pay_time = NULL, remind_time = NULL,
       entry_time = GREATEST(TIMESTAMP(CURDATE()) + INTERVAL 1 MINUTE, NOW() - INTERVAL 490 MINUTE),
       update_time = NOW()
 WHERE id = 103;

-- 100-102 只用来把「今日入场」撑到 4，入场时间分散开，避免四单时间一模一样穿帮
UPDATE parking_order
   SET status = 0, pay_status = 0, arrear_status = 0,
       exit_time = NULL, duration = NULL, amount = NULL, pay_time = NULL, remind_time = NULL,
       entry_time = GREATEST(TIMESTAMP(CURDATE()) + INTERVAL 1 MINUTE, NOW() - INTERVAL 300 MINUTE),
       update_time = NOW()
 WHERE id = 100;

UPDATE parking_order
   SET status = 0, pay_status = 0, arrear_status = 0,
       exit_time = NULL, duration = NULL, amount = NULL, pay_time = NULL, remind_time = NULL,
       entry_time = GREATEST(TIMESTAMP(CURDATE()) + INTERVAL 1 MINUTE, NOW() - INTERVAL 180 MINUTE),
       update_time = NOW()
 WHERE id = 101;

UPDATE parking_order
   SET status = 0, pay_status = 0, arrear_status = 0,
       exit_time = NULL, duration = NULL, amount = NULL, pay_time = NULL, remind_time = NULL,
       entry_time = GREATEST(TIMESTAMP(CURDATE()) + INTERVAL 1 MINUTE, NOW() - INTERVAL 60 MINUTE),
       update_time = NOW()
 WHERE id = 102;

-- ---------- 3. 历史脏单软删 ----------
UPDATE parking_order
   SET is_deleted = 1, update_time = NOW()
 WHERE id = 110 AND is_deleted = 0;

-- ---------- 3.5 进行中订单对应的车位标为占用 ----------
-- 种子数据里 100-103 这四个车位是「空闲」，但订单还在进行中 —— 车位图会和订单对不上，
-- 而且每演一场（入场占一个、出场释放一个）占用数就漂 1。这里按订单补正。
UPDATE parking_space ps
  JOIN parking_order o ON o.space_id = ps.id
   SET ps.status = 1, ps.update_time = NOW()
 WHERE o.id BETWEEN 100 AND 103
   AND o.is_deleted = 0 AND o.status = 0
   AND ps.is_deleted = 0 AND ps.status = 0;

-- ---------- 4. 今日统计按事实重算（先改，缺行再补） ----------
-- 注意：parking_stats.area 为 NULL 时唯一键 alive_date_area 也是 NULL，
-- MySQL 的唯一索引允许多个 NULL，所以「INSERT ... ON DUPLICATE KEY」在这里不生效，
-- 只能用 UPDATE + 条件 INSERT，且两处的口径必须一致。
UPDATE parking_stats s
   SET s.total_spaces    = (SELECT COUNT(*) FROM parking_space WHERE is_deleted = 0),
       s.occupied_spaces = (SELECT COUNT(*) FROM parking_space WHERE is_deleted = 0 AND status = 1),
       s.entry_count     = (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND DATE(entry_time) = CURDATE()),
       s.exit_count      = (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND DATE(exit_time) = CURDATE()),
       s.total_income    = (SELECT COALESCE(SUM(amount), 0) FROM payment_record WHERE pay_status = 1 AND DATE(pay_time) = CURDATE()),
       s.update_time     = NOW()
 WHERE s.stat_date = CURDATE();

SET @has_today = (SELECT COUNT(*) FROM parking_stats WHERE stat_date = CURDATE());
SET @new_id = (SELECT COALESCE(MAX(id), 0) + 1 FROM parking_stats);

INSERT INTO parking_stats (id, stat_date, area, total_spaces, occupied_spaces,
                           entry_count, exit_count, total_income, avg_duration,
                           create_time, update_time, is_deleted)
SELECT @new_id, CURDATE(), NULL,
       (SELECT COUNT(*) FROM parking_space WHERE is_deleted = 0),
       (SELECT COUNT(*) FROM parking_space WHERE is_deleted = 0 AND status = 1),
       (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND DATE(entry_time) = CURDATE()),
       (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND DATE(exit_time) = CURDATE()),
       (SELECT COALESCE(SUM(amount), 0) FROM payment_record WHERE pay_status = 1 AND DATE(pay_time) = CURDATE()),
       0, NOW(), NOW(), 0
 WHERE @has_today = 0;

COMMIT;

-- ---------- 5. 校验：照这三行对屏 ----------------------------------------
SELECT '今日统计' AS item,
       CONCAT('入场 ', entry_count, ' / 出场 ', exit_count,
              ' / 收入 ', total_income, ' / 在场 ', occupied_spaces,
              ' / 车位 ', total_spaces) AS value
  FROM parking_stats WHERE stat_date = CURDATE();

SELECT '进行中订单' AS item, COUNT(*) AS value
  FROM parking_order WHERE is_deleted = 0 AND status = 0;

SELECT '待结算车辆（镜头③）' AS item,
       CONCAT('入场 ', entry_time, '（已停 ', TIMESTAMPDIFF(MINUTE, entry_time, NOW()), ' 分钟）→ 预计应付 ',
              CASE WHEN TIMESTAMPDIFF(MINUTE, entry_time, NOW()) <= 30 THEN 0.00
                   ELSE LEAST(15.00, CEIL((TIMESTAMPDIFF(MINUTE, entry_time, NOW()) - 30) / 60) * 2.00)
              END, ' 元') AS value
  FROM parking_order WHERE id = 103;

SELECT '今日待支付流水' AS item, COUNT(*) AS value
  FROM payment_record WHERE pay_status = 0;
