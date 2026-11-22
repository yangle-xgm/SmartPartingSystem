-- ============================================================
-- 答辩演示 · 复位（幂等，可反复执行）
--
-- 用途：演完一场想再演一遍、或演练时演砸了要回到起点。
-- 做的事和「演示前校准.sql」的 1-2 段一致 —— 清掉今天演出来的数据，
-- 并把 100-103 复位成「今天进行中」（入场时间重新锚定到当前时刻之前）。
--
-- 反过来说：答辩当天开演前，直接跑「演示前校准.sql」就够，它多了一步脏单清理和校验输出，
-- 不必两个都跑；两个脚本都会把库带回同一个起点。
--
-- 执行：
--   cd "D:/JAVA EE/SmartPartingSystem"
--   docker exec -i -e MYSQL_PWD=21491879 sp-mysql mysql -uroot --default-character-set=utf8mb4 \
--     smart_parking < docs/sql/演示后复原.sql
-- ============================================================
SET NAMES utf8mb4;
-- 容器是 UTC，库里的业务时间是北京时间墙上时钟，必须显式对齐，否则 NOW() 慢 8 小时
SET time_zone = '+08:00';
START TRANSACTION;

-- ---------- 1. 清掉今天演出来的订单 / 流水 / 分润 / 通知 ----------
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

-- ---------- 2. 种子订单 100-103 复位成「今天进行中」 ----------
-- 入场时间必须重新锚定：写死某个钟点，第二天就会被补偿任务判超时结算，
-- 看板立刻变成「入场 0 / 出场 4 / 收入 30」。
UPDATE parking_order
   SET status = 0, pay_status = 0, arrear_status = 0,
       exit_time = NULL, duration = NULL, amount = NULL, pay_time = NULL, remind_time = NULL,
       entry_time = GREATEST(TIMESTAMP(CURDATE()) + INTERVAL 1 MINUTE, NOW() - INTERVAL 490 MINUTE),
       update_time = NOW()
 WHERE id = 103;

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

-- ---------- 3. 进行中订单对应的车位标为占用 ----------
-- 种子数据里 100-103 的车位是空闲态，和订单状态不一致；不复位会让占用数每演一场漂 1
UPDATE parking_space ps
  JOIN parking_order o ON o.space_id = ps.id
   SET ps.status = 1, ps.update_time = NOW()
 WHERE o.id BETWEEN 100 AND 103
   AND o.is_deleted = 0 AND o.status = 0
   AND ps.is_deleted = 0 AND ps.status = 0;

-- ---------- 4. 今日统计按事实重算 ----------
UPDATE parking_stats s
   SET s.total_spaces    = (SELECT COUNT(*) FROM parking_space WHERE is_deleted = 0),
       s.occupied_spaces = (SELECT COUNT(*) FROM parking_space WHERE is_deleted = 0 AND status = 1),
       s.entry_count     = (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND DATE(entry_time) = CURDATE()),
       s.exit_count      = (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND DATE(exit_time) = CURDATE()),
       s.total_income    = (SELECT COALESCE(SUM(amount), 0) FROM payment_record WHERE pay_status = 1 AND DATE(pay_time) = CURDATE()),
       s.update_time     = NOW()
 WHERE s.stat_date = CURDATE();

COMMIT;

-- ---------- 5. 校验 ----------
SELECT '今日统计' AS item,
       CONCAT('入场 ', entry_count, ' / 出场 ', exit_count,
              ' / 收入 ', total_income, ' / 在场 ', occupied_spaces) AS value
  FROM parking_stats WHERE stat_date = CURDATE();
SELECT '今日残留' AS item,
       CONCAT('订单 ', (SELECT COUNT(*) FROM parking_order WHERE is_deleted = 0 AND create_time >= CURDATE() AND id NOT BETWEEN 100 AND 110),
              ' / 流水 ', (SELECT COUNT(*) FROM payment_record WHERE create_time >= CURDATE()),
              ' / 通知 ', (SELECT COUNT(*) FROM notification WHERE create_time >= CURDATE())) AS value;
