package com.virtheart.palink.testsupport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Plugin;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 门控真库类的取证件（Task 11 fix round 1 从 {@code PersonaConfirmLiveTest} 抽出来）。
 *
 * <p><b>为什么有这个东西</b>：那三条"Java 层没有观测面"的账（{@code WHERE} 里到底有没有那一列、
 * 两个 {@code @Param} 各落到哪一列、整会话那条查询带没带 TTL 条件）只有从 MyBatis 自己手里拿才拿得到。
 * 上一版把这些口子写在门控类里（1751 行的一半是它们），下一个门控类要用就得抄一遍——
 * 抄一遍就会漂移，所以抽在这里。
 *
 * <p><b>两条取证线，分工要读清楚</b>：
 * <ul>
 *   <li>{@link #capture} 起的<b>日志接管</b>：接 Logback 的事件，既拿 MyBatis DEBUG 那三行
 *       （{@code ==> Preparing} / {@code ==> Parameters} / {@code <== Updates: n}），也拿业务类的
 *       INFO/WARN（回收器那句汇总、轮询器那句失败）。"影响了几行"这种回数只有那条日志里有，
 *       而它天然依赖日志格式——用它的断言必须是<b>还有行为断言陪着</b>的那一类。</li>
 *   <li>{@link StatementRecorder}：MyBatis 插件缝上的<b>渲染后语句与按位参数</b>。
 *       承重的 SQL 谓词钉走这一条：它不认日志格式，参数值是 MyBatis 递给 {@code PreparedStatement}
 *       的那一份原样，不是打出来再被我们解析回来的。</li>
 * </ul>
 *
 * <p><b>本类不改生产配置</b>：{@link RecordingConfiguration} 只在显式
 * {@code @Import} 它的门控测试上下文里装那个插件；没导入的上下文一个 bean 都不多。
 *
 * <p>用法（门控类里）：
 * <pre>
 * &#64;Import(SqlForensics.RecordingConfiguration.class)
 * class SomeLiveTest {
 *     &#64;Autowired private SqlForensics.StatementRecorder recorder;   // 承重的语句/参数钉
 *     private final SqlForensics forensics = ...;                     // new SqlForensics(dataSource)
 * }
 * </pre>
 */
public final class SqlForensics {

    /** {@link #statement} 把三段日志拼成一行时用的分隔符；{@link #whereTail} 按它先分段。 */
    public static final String SEGMENT_SEPARATOR = " || ";

    private final DataSource dataSource;

    /** 日志接管的现场（key 是挂 appender 的类；mapper 接口也按它取 logger 名）。 */
    private final Map<Class<?>, Capture> captures = new LinkedHashMap<>();

    /**
     * @param dataSource 当前测试上下文的数据源（命令行覆盖之后指向一次性容器）
     */
    public SqlForensics(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * 一处日志接管的现场：appender 与它改动前的 level/additive，{@link #releaseCaptures} 按这个还原。
     *
     * @param appender         接事件的环形表
     * @param previousLevel    这个 logger 原本的 level（null 表示原本继承父级）
     * @param previousAdditive 原本是否向 root 传递（关掉它是为了门控类故意的失败路径不刷屏）
     */
    public record Capture(ListAppender<ILoggingEvent> appender, Level previousLevel, boolean previousAdditive) {
    }

    /**
     * 接住某个类（或某个 mapper 接口）的日志。
     *
     * <p>additive 关掉：门控类故意走失败路径（撞键、改卡抛、会话被抽掉），那些堆栈不该为了看它们
     * 把控制台刷一遍；要看的内容都由 {@link #statement} 与用例自己从 appender 里读。
     *
     * @param owner    logger 名对应的类（mapper 接口就写接口）
     * @param sqlDebug 是否把 level 压到 DEBUG：MyBatis 的 {@code ==> Preparing} 只在 DEBUG 出
     * @return 这一处的接管现场（同一个类重复调用返回同一个，事件累加不清空，用例按内容取）
     */
    public Capture capture(Class<?> owner, boolean sqlDebug) {
        Capture existing = captures.get(owner);
        if (existing != null) {
            return existing;
        }
        Logger logger = (Logger) LoggerFactory.getLogger(owner);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Capture capture = new Capture(appender, logger.getLevel(), logger.isAdditive());
        logger.addAppender(appender);
        logger.setAdditive(false);
        if (sqlDebug) {
            logger.setLevel(Level.DEBUG);
        }
        captures.put(owner, capture);
        return capture;
    }

    /** 还原 {@link #capture} 动过的 level 与 additive 并摘掉 appender：别把 DEBUG 留给后面每一个测试类。 */
    public void releaseCaptures() {
        captures.forEach((owner, capture) -> {
            Logger logger = (Logger) LoggerFactory.getLogger(owner);
            logger.detachAppender(capture.appender());
            logger.setLevel(capture.previousLevel());
            logger.setAdditive(capture.previousAdditive());
        });
        captures.clear();
    }

    /**
     * 读回真发出去的那条语句：{@code ==> Preparing} + 紧跟的 {@code ==> Parameters}
     * + 它回读的 {@code <== Updates: n}（n 就是"几行受影响"的真值，越权那一笔账要的就是这个 0）。
     *
     * <p>取<b>最后</b>一条匹配的：一个用例里同一条语句可能发好几次，要的是刚发生的那一次。
     * 键要取<b>语句特有的形状</b>而不是表名——表名同样的语句（如 {@code @Select} 与 wrapper 那条）
     * 会互相顶位置，那时这条断言就钉在别的语句上而仍然绿。
     *
     * @param capture {@link #capture} 接下来的现场
     * @param contains 用来认这条语句的关键字（列名或谓词片段）
     * @return 三段拼起来的一行；一条都没抓到就把已抓到的全部列出来再失败
     */
    public String statement(Capture capture, String contains) {
        List<ILoggingEvent> events = capture.appender().list;
        for (int i = events.size() - 1; i >= 0; i--) {
            String preparing = events.get(i).getFormattedMessage();
            if (!preparing.contains("Preparing:") || !preparing.contains(contains)) {
                continue;
            }
            StringBuilder one = new StringBuilder(preparing);
            for (int j = i + 1; j < events.size(); j++) {
                String next = events.get(j).getFormattedMessage();
                if (next.contains("Preparing:")) {
                    break;
                }
                if (next.contains("Parameters:") || next.contains("Updates:") || next.contains("Total:")) {
                    one.append(SEGMENT_SEPARATOR).append(next.trim());
                }
                if (next.contains("Updates:")) {
                    break;
                }
            }
            return one.toString();
        }
        throw new AssertionError("没抓到含「" + contains + "」的 SQL，已抓到：" + sqlDump(capture));
    }

    /**
     * @param capture 接管现场
     * @return 这个 logger 到目前为止发出的全部语句（证据行与失败信息用）
     */
    public String sqlDump(Capture capture) {
        List<String> all = new ArrayList<>();
        for (ILoggingEvent event : capture.appender().list) {
            String text = event.getFormattedMessage();
            if (text.contains("Preparing:")) {
                all.add(text.trim());
            }
        }
        return String.join(" ;; ", all);
    }

    /**
     * @param statement {@link #statement} 拼出来的那三段
     * @return MyBatis 回读的"影响了几行"（越权那一笔账要钉的就是这个 0）
     */
    public static String affectedRows(String statement) {
        int at = statement.indexOf("Updates:");
        assertThat(at).as("这条语句没回读影响行数，取证失败：" + statement).isNotNegative();
        return statement.substring(at + "Updates:".length()).trim().split("[^0-9-]")[0].trim();
    }

    /**
     * 取一条语句的 {@code WHERE} 谓词段。
     *
     * <p><b>先按 {@link #SEGMENT_SEPARATOR} 分段</b>再截：{@link #statement} 返回的是
     * "Preparing ‖ Parameters ‖ Total" 拼起来的一行，直接从 {@code lastIndexOf("WHERE")} 截到结尾
     * 会把 {@code Parameters:} 那段也算进"谓词"里——那时 {@code doesNotContain("expires_at")}
     * 断的就不是谓词而是参数值，参数里出现这个子串就会翻（Task 11 fix round 1 第 6 条）。
     *
     * @param statement {@link #statement} 拼出来的一行，或 {@link StatementRecorder.Recorded#sql()}
     * @return 从 {@code WHERE} 到 Preparing 段结尾的那一段
     */
    public static String whereTail(String statement) {
        int separator = statement.indexOf(SEGMENT_SEPARATOR);
        String preparing = separator < 0 ? statement : statement.substring(0, separator);
        int where = preparing.lastIndexOf("WHERE");
        assertThat(where).as("这条语句里根本没有 WHERE，取谓词失败：" + preparing).isNotNegative();
        return preparing.substring(where);
    }

    /**
     * 裸 JDBC 发一条查询，把每一格折成字符串（{@code null} 折成字面 "NULL"，让"没有"与"空串"分得开）。
     *
     * @param sql  带占位符的语句
     * @param args 按位的参数（只走占位符，不拼字面量）
     * @return 逐行逐列的字符串表
     * @throws SQLException 读不到——那是环境问题不是行为不对，报告里按环境说
     */
    public List<List<String>> query(String sql, Object... args) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                int columns = rs.getMetaData().getColumnCount();
                List<List<String>> rows = new ArrayList<>();
                while (rs.next()) {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= columns; i++) {
                        row.add(rs.getObject(i) == null ? "NULL" : String.valueOf(rs.getObject(i)));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    /**
     * @param sql  恰好回一行一列的查询
     * @param args 按位参数
     * @return 那一格（{@code null} 折成字面 "NULL"）
     * @throws SQLException 读不到
     */
    public String scalar(String sql, Object... args) throws SQLException {
        List<List<String>> rows = query(sql, args);
        assertThat(rows).as("这条查询没回恰好一行：" + sql).hasSize(1);
        return rows.get(0).get(0);
    }

    /**
     * @param sql  一条 {@code SELECT COUNT(*)}
     * @param args 按位参数
     * @return 行数
     * @throws SQLException 读不到
     */
    public int count(String sql, Object... args) throws SQLException {
        return Integer.parseInt(scalar(sql, args));
    }

    /**
     * @param capture 接管现场
     * @param contains 关键字
     * @return 含该关键字的日志原文列表（顺序即发生顺序）
     */
    public static List<String> messagesContaining(Capture capture, String contains) {
        List<String> hit = new ArrayList<>();
        for (ILoggingEvent event : capture.appender().list) {
            if (event.getFormattedMessage().contains(contains)) {
                hit.add(event.getFormattedMessage());
            }
        }
        return hit;
    }

    /**
     * @param capture 接管现场
     * @param contains 关键字
     * @return 最后一条含该关键字的日志
     */
    public static String lastLog(Capture capture, String contains) {
        List<String> hit = messagesContaining(capture, contains);
        assertThat(hit).as("没抓到含「" + contains + "」的日志").isNotEmpty();
        return hit.get(hit.size() - 1);
    }

    /**
     * MyBatis 插件缝上的语句记录器：在 {@code StatementHandler#prepare} 那一刻记下
     * <b>渲染后的语句</b>与<b>按位的参数值</b>。
     *
     * <p><b>为什么是 {@code prepare} 上的插件而不是 {@code StatementInspector}</b>（本轮选缝的理由）：
     * 本仓的 MyBatis 是 3.5.19（{@code javap org.apache.ibatis.session.Configuration} 里只有
     * {@code getInterceptors}/{@code addInterceptor}，<b>没有</b> {@code setStatementInspector}），
     * 那条缝在这个版本上根本不存在。而 {@code StatementHandler} 这一层反而拿得更全：
     * {@code BoundSql#getSql()} 就是要递给驱动的那份文本，
     * {@code getParameterMappings()} 给出 {@code ?} 的顺序，
     * 参数值按 {@code DefaultParameterHandler} 同一套取法从 {@code BoundSql} 里读出来——
     * 于是"谓词在不在"与"两个参数各落到哪一列"这两件事都不用再从 DEBUG 日志文本里解析。
     *
     * <p>只记不拦：{@link #intercept} 末尾原样 {@code proceed()}，一个字节都不改。
     */
    @Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class,
        Integer.class}))
    public static final class StatementRecorder implements Interceptor {

        /** 记下来的语句（并发写：轮询器线程与测试线程都在同一个插件实例上）。 */
        private final List<Recorded> records = new CopyOnWriteArrayList<>();

        /**
         * 一条语句在它被 prepare 的那一刻的形状。
         *
         * @param sql             渲染后的语句（带 {@code ?}），不是日志行
         * @param parameterValues 按 {@code ?} 的顺序折成 {@code 值(类型简名)} 的参数表。属性路径取不到时
         *                        <b>不</b>报"取不到"——本类 {@code parameterValues} 最后那条 {@code else}
         *                        是按单参数方法写的，会把整包 {@code parameterObject} 当值打出来；真为 null
         *                        的那格打 {@code NULL}。所以"缺属性"与"值是 null"在这一格里塌成同一个串，
         *                        要分辨只能看它是不是整包对象（钉参数落列的用例因此逐位 {@code containsExactly}
         *                        比，不靠这段文字自己报警）
         */
        public record Recorded(String sql, List<String> parameterValues) {

            /**
             * @return 这条语句的 {@code WHERE} 谓词段（没有 WHERE 就失败，不返回整条糊过去）
             */
            public String whereTail() {
                return SqlForensics.whereTail(sql);
            }
        }

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            BoundSql boundSql = ((StatementHandler) invocation.getTarget()).getBoundSql();
            records.add(new Recorded(boundSql.getSql(), parameterValues(boundSql)));
            return invocation.proceed();
        }

        @Override
        public Object plugin(Object target) {
            // 只给 StatementHandler 套代理：Executor / ResultSetHandler 那两层每条语句都要多绕一次，白付钱
            return target instanceof StatementHandler ? Plugin.wrap(target, this) : target;
        }

        @Override
        public void setProperties(Properties properties) {
            // 这个插件没有可调项
        }

        /** 清空：一条账只认"我这一步发出去的那条"，不然同一个键会被上一条用例的句子顶住。 */
        public void clear() {
            records.clear();
        }

        /**
         * @return 目前记下的全部语句（失败信息与证据行用）
         */
        public List<Recorded> all() {
            return List.copyOf(records);
        }

        /**
         * 取<b>最后</b>一条含该键的语句。
         *
         * @param contains 语句特有的形状（如 {@code AND (tool_call_id = ?}），不是表名
         * @return 那一条
         */
        public Recorded last(String contains) {
            for (int i = records.size() - 1; i >= 0; i--) {
                if (records.get(i).sql().contains(contains)) {
                    return records.get(i);
                }
            }
            throw new AssertionError("插件缝里没抓到含「" + contains + "」的语句，已抓到：" + dump());
        }

        /**
         * @return 全部语句拼起来的一串（失败信息用）
         */
        public String dump() {
            List<String> all = new ArrayList<>();
            for (Recorded record : records) {
                all.add(record.sql() + " «" + record.parameterValues() + "»");
            }
            return String.join(" ;; ", all);
        }

        /**
         * 按 {@code ?} 的顺序把参数值折出来，取法与 MyBatis 的 {@code DefaultParameterHandler} 一致：
         * 动态标签塞进来的附加参数 → 整包就是参数本身（单参数方法）→ 属性路径。
         *
         * @param boundSql 这条语句的绑定现场
         * @return 与 {@code ?} 同序的 {@code 值(类型简名)} 列表
         */
        private static List<String> parameterValues(BoundSql boundSql) {
            Object parameterObject = boundSql.getParameterObject();
            MetaObject meta = parameterObject == null ? null : SystemMetaObject.forObject(parameterObject);
            List<String> values = new ArrayList<>();
            for (ParameterMapping mapping : boundSql.getParameterMappings()) {
                String property = mapping.getProperty();
                Object value;
                if (boundSql.hasAdditionalParameter(property)) {
                    value = boundSql.getAdditionalParameter(property);
                }
                else if (parameterObject == null) {
                    value = null;
                }
                else if (meta != null && meta.hasGetter(property)) {
                    value = meta.getValue(property);
                }
                else {
                    // 单参数方法（如 selectById）：parameterObject 就是那个标量，属性路径找不到它自己
                    value = parameterObject;
                }
                values.add(value == null ? "NULL" : value + "(" + value.getClass().getSimpleName() + ")");
            }
            return List.copyOf(values);
        }
    }

    /**
     * 门控测试上下文的语句记录配置：{@code @Import(SqlForensics.RecordingConfiguration.class)} 才生效。
     *
     * <p>走 {@code ConfigurationCustomizer} 而不是直接把插件当 {@code @Bean Interceptor} 交给自动配置：
     * 那条路会把插件装进<b>每一个</b>用到这套自动配置装配出的 {@code SqlSessionFactory} 的上下文里，
     * 而本类要的只是"我这一个门控类里看得见的语句"。customizer 拿到 {@code Configuration} 之后
     * {@code addInterceptor}，作用面就是导入它的那个上下文。
     */
    @TestConfiguration
    public static class RecordingConfiguration {

        /**
         * @return 记录器本身（测试类按类型注入它来 {@code clear()} 与取语句）
         */
        @Bean
        public StatementRecorder sqlStatementRecorder() {
            return new StatementRecorder();
        }

        /**
         * @param recorder 上面那个记录器
         * @return 把记录器装进这个上下文的 MyBatis 配置
         */
        @Bean
        public com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer sqlStatementRecorderCustomizer(
            StatementRecorder recorder) {
            return configuration -> configuration.addInterceptor(recorder);
        }
    }
}
