-- 增量脚本 2026-12-24
-- 说明：manage_dock_settings 新增飞行器限高、限远、限远开关状态字段

ALTER TABLE `manage_dock_settings`
    ADD COLUMN `height_limit` int DEFAULT NULL COMMENT 'The max flight height of the aircraft, unit: m.' AFTER `remaining_power_for_return_home`,
    ADD COLUMN `distance_limit` int DEFAULT NULL COMMENT 'The max flight distance of the aircraft, unit: m.' AFTER `height_limit`,
    ADD COLUMN `distance_limit_state` int DEFAULT NULL COMMENT 'The switch state of the distance limit, 0: disabled, 1: enabled.' AFTER `distance_limit`;
