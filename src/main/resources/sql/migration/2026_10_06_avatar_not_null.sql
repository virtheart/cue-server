-- 2026-10-06 头像列迁移：可空的历史 URL → 本桶对象 key（NOT NULL，空串=还没有头像）
-- 目标形状就是仓库里的 cue_user.sql:8 / cue_agent.sql:8（Task 3 已改）：`avatar` VARCHAR(255) NOT NULL
-- 老库现状（spec §2.3 表格里那两行）：cue_user.avatar = VARCHAR(512) DEFAULT NULL，cue_agent.avatar = VARCHAR(255) DEFAULT NULL
--
-- 执行方式：选定目标库再灌，脚本里不写死库名，同一份文件可以在预发和正式各跑一次
--   docker exec -i <容器> mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 cue < src/main/resources/sql/migration/2026_10_06_avatar_not_null.sql
--   --default-character-set=utf8mb4 不是可选装饰：末态那两条 MODIFY 要往列上写中文 COMMENT，
--   客户端字符集不对就写成一串 mojibake，而下面所有校验数的是值与形状、一条都不看注释内容 —— 全 0 也照样交出一个坏库。
--
-- 【执行前的三个硬前置】
--   1) 先备份正式库：MySQL 里每条 DDL 都隐式提交，脚本中途失败不会撤销已经跑掉的部分。
--      重跑能收敛（本脚本验过），但只有备份能兜底。
--   2) 停后端、走维护窗口再跑：每次执行都会把下面的 MODIFY 全部重跑一遍，改列宽在 MySQL 8.0 是 ALGORITHM=COPY
--      的整表重建；而且第 1 步会把 NOT NULL 从在跑的列上临时摘掉，直到第 4 步才装回去 ——
--      这段窗口里应用写空头像是合法的。行数大的库每次都是真重建，别把它当廉价的定时任务反复执行。
--   3) 不要加 mysql --force：--force 会越过第 4 步的 1138 继续往下跑，把「一处失败、当场停下」变成一串噪音。
-- 可重复执行：全程只用 ALTER TABLE ... MODIFY COLUMN（ADD/DROP COLUMN 不幂等，第二遍会报重复列），
-- UPDATE 的 WHERE 只命中 NULL，回填过一次就不再匹配 —— 第二遍不改数据（DDL 仍会重跑，见上面前置第 2 条）。
-- 顺序固定（spec §2.3「回填 → 改长度 → 加 NOT NULL」）：放宽 → 回填 → 收长度 → 加约束；
--   ALTER ... NOT NULL 必须在回填之后执行：先加约束，老库的 NULL 行会把第 4 步直接顶成 1138（实测），回填再也跑不进去。
--   先收长度：256~512 字符的历史外链会在缩列这一步报 1265，脚本半途而废，空值行还留在库里。
-- 严格模式是这份脚本的安全垫：默认 sql_mode 含 STRICT_TRANS_TABLES，InnoDB 上的超长值是报错（1265）而不是静默截断，
--   给还有 NULL 的列加 NOT NULL 也是报错（1138）而不是被悄悄改成隐式默认值。宁可停在第 3、4 步让 owner 处理那几行，
--   也不要得到一条被砍断的坏 URL，或一库"断言全 0、其实每行都填了垃圾"的数据。第 0 步会先给出严格模式的判定。
--
-- 列宽为什么只动 cue_user：老库 cue_user.avatar 是 512，必须先抬到上界，才能保证回填真正发生在任何收长度之前；
--   cue_agent.avatar 老库就是 255 且已可空，抬到 512 再收回只多出两次整表重建，
--   外加一段"这列既接受 >255 的值又可空"的窗口，没有收益 —— 所以它的列宽全程不动，只在第 4 步补约束和 COMMENT。
--
-- 【这份脚本不管"填什么头像"】默认头像不再是"库里写死同一个 key"，改成按用户名一人一张：
--   新注册的由 DefaultAvatar 在建号时取 Cravatar 生成图并落进 users/{userId}/ 就当场写进这一列；
--   跑这份脚本之前就已存在的老用户，用门控测试类补：
--     mvn -B test -Dtest=AvatarBackfillTest -Dpalink.backfill.avatar=true   （要后端那套 .env 指向的库与桶）
--   所以这里第 2 步只做一件事：把 NULL 归成空串。空串的含义是"还没有头像"，
--   读取侧 AvatarView.url 对空串给 null，端上退回首字占位——这是个能看、能等、不会 404 的中间态，
--   比"每人都指向同一张占位图"或"指向一个还不存在的 key"都诚实。
-- 【执行前必改】没有。这一版脚本不含任何占位文本，可以直接灌。
-- 【第 3 步的前置条件】历史外链（oss.virtheart.com/...）中长度 >255 的行会让收长度失败。
--   这批行由 Step 4 的重传负责：下载外链 → 走新上传管道 → 改存短 key。第 0 步的预检会先把它们数列出来。

-- 0) 预检：只读。给出严格模式的判定（不是打印，是看得懂的结论）、两张表的当前形状，还有会卡住收长度的行
SELECT IF(@@sql_mode LIKE '%STRICT_TRANS_TABLES%',
          'PASS 严格模式：超长与空值都会报错，可以跑本脚本',
          'FAIL 停下：用严格模式重跑 —— 非严格模式下缩列会静默截断历史外链，加 NOT NULL 会把 NULL 改成隐式默认值，本脚本的安全垫全都不成立')
     AS strict_mode_check, @@sql_mode AS current_sql_mode;
SELECT `table_name`, `is_nullable`, `character_maximum_length`
  FROM `information_schema`.`columns`
 WHERE `table_schema` = DATABASE() AND `column_name` = 'avatar'
   AND `table_name` IN ('cue_user', 'cue_agent');
SELECT COUNT(*) AS user_over_255  FROM `cue_user`  WHERE CHAR_LENGTH(`avatar`) > 255;
SELECT COUNT(*) AS agent_over_255 FROM `cue_agent` WHERE CHAR_LENGTH(`avatar`) > 255;
SELECT COUNT(*) AS user_legacy_url  FROM `cue_user`  WHERE `avatar` LIKE 'http%';
SELECT COUNT(*) AS agent_legacy_url FROM `cue_agent` WHERE `avatar` LIKE 'http%';
-- 这一条是"还有多少行等着补默认头像"，回填测试类的处理范围与它一致（NULL 归成 '' 之后就是 avatar = ''）
SELECT COUNT(*) AS user_blank_to_fill FROM `cue_user` WHERE `avatar` IS NULL OR `avatar` = '';

-- 1) 放宽：只把 cue_user 抬到 512。从这一刻起到收长度之前，任何写动作都不可能丢字节
ALTER TABLE `cue_user`  MODIFY COLUMN `avatar` VARCHAR(512) NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；对外展示时由服务端展成 URL';

-- 2) 归一：NULL → 空串。只此一步，不填任何具体头像（一人一张的默认头像由代码生成，见文件头）。
--    括号是必需的：不括起来 AND 会只绑住后半个条件；这里虽然只剩一个条件，留着括号是为了下次加条件时不踩同一个坑。
UPDATE `cue_user`  SET `avatar` = '' WHERE `avatar` IS NULL;
UPDATE `cue_agent` SET `avatar` = '' WHERE `avatar` IS NULL;

-- 3) 收长度：512 → 255，只有 cue_user 需要（cue_agent 全程没离开 255，压根不存在这一步）。
--    仍有 >255 的行会在这里中止，库里数据一个字节都没少。
--    MySQL 8.0 实测：缩列带着超长数据报 1265（Data truncated for column，ER_TRUNCATED_WRONG_VALUE_FOR_FIELD），
--    1406（Data too long）是 INSERT/UPDATE 那条路，两者都只在严格模式下成立。
ALTER TABLE `cue_user`  MODIFY COLUMN `avatar` VARCHAR(255) NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；对外展示时由服务端展成 URL';

-- 4) 加约束：NOT NULL，与 cue_user.sql / cue_agent.sql 的新库形状对齐（新建库直接就是这形状，不需要这份脚本）
--    cue_agent 在这里第一次改列：宽度不变，只补 NOT NULL 属性并把老 COMMENT 换成新文案。
--    这一步能看到的失败（都是实测）：列里还有 NULL → ERROR 1138（Invalid use of NULL value）中止，
--    第 2 步跑过之后正常不会遇到，遇到说明有并发写把 NULL 塞了回来（那段时间应用是停着的，见前置第 2 条）。
--    1048（Column 'avatar' cannot be null）是 INSERT/UPDATE 那条路，也就是约束装上之后应用写 NULL 会拿到的错。
--    空串则拦不住：NOT NULL 认 '' 合法，这正是"还没有头像"要的形状。
ALTER TABLE `cue_user`  MODIFY COLUMN `avatar` VARCHAR(255) NOT NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；对外展示时由服务端展成 URL';
ALTER TABLE `cue_agent` MODIFY COLUMN `avatar` VARCHAR(255) NOT NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；对外展示时由服务端展成 URL';

-- 校验：这四条都必须返回 0，rc=0 本身不算通过。
--   missing 数的是 NULL —— 第 2 步之后不该再有，有就是第 4 步已经撞 1138 停在那儿了。
--   junk_value 数的是"既不是本桶 key、也不是历史外链、也不是空串"的第三种形状。老 COMMENT 里写过
--   "对象 key 或应用内路径"，真有过这种值的话它会一路通过约束，然后在 Task 5 被拼成一个不存在对象的直链（前端 404）。
--   注意空串在这里被明确排除：它是本脚本认可的合法中间态，不是垃圾；把它算进 junk 会让每条都非 0，
--   于是这条校验再也没人能看懂。"还有多少人没补上默认头像"由上面那条 user_blank_to_fill 与下面的 blank_now 看。
SELECT COUNT(*) AS user_missing  FROM `cue_user`  WHERE `avatar` IS NULL;
SELECT COUNT(*) AS agent_missing FROM `cue_agent` WHERE `avatar` IS NULL;
SELECT COUNT(*) AS user_junk_value  FROM `cue_user`  WHERE `avatar` <> '' AND `avatar` NOT LIKE 'users/%' AND `avatar` NOT LIKE 'http%';
SELECT COUNT(*) AS agent_junk_value FROM `cue_agent` WHERE `avatar` <> '' AND `avatar` NOT LIKE 'users/%' AND `avatar` NOT LIKE 'http%';
SELECT COUNT(*) AS user_blank_now  FROM `cue_user`  WHERE `avatar` = '';
SELECT COUNT(*) AS agent_blank_now FROM `cue_agent` WHERE `avatar` = '';
--   junk_value 非 0 不一定是本脚本写坏的：得逐行决定是回填还是留成外链。
--   再多打一条能"看"的：上面几条数的都是形状，一个照样以 users/ 开头却粘错了的 key（别人的命名空间、
--   上一个环境的 key、复制时掉了尾巴）全 0 也照样通过，而 ObjectUrl 会照着它拼出一个不存在对象的直链。
--   把真正写进库的值打出来过一遍眼，是这里唯一能逮住"形状对、内容错"的手段。
SELECT DISTINCT `avatar` FROM `cue_user` LIMIT 5;

-- 校验（"不留双轨"的哨兵）：库里还有多少历史外链没重传进桶。AvatarView 那条 isLegacyUrl 分支（外链原样返回、
--   不拼直链）是为这批行留的临时兼容，不是永久设施，而此前没有任何东西会让"忘了删它"变得看得见。
--   非 0 = spec §2.3 那批外链还没迁完（Task 4 Step 4 的重传），继续留着这条分支，这不是本脚本失败；
--   这两条到 0 的那天，请把 AvatarKeys.isLegacyUrl 和 AvatarView 里那条三元分支一起删掉 ——
--   多留一代，将来再混进一条外链就会被静默当成合法 URL，再也不会有人报警。
SELECT COUNT(*) AS user_legacy_remaining  FROM `cue_user`  WHERE `avatar` LIKE 'http%';
SELECT COUNT(*) AS agent_legacy_remaining FROM `cue_agent` WHERE `avatar` LIKE 'http%';

-- 校验：两张表都应是 NO | 255
SELECT `table_name`, `is_nullable`, `character_maximum_length`
  FROM `information_schema`.`columns`
 WHERE `table_schema` = DATABASE() AND `column_name` = 'avatar'
   AND `table_name` IN ('cue_user', 'cue_agent');
