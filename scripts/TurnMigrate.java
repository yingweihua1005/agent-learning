import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;

/** 仅在已停写、备份验证完成的部署窗口执行。两次调用之间先核对 V7 数据。 */
public class TurnMigrate {
    private static final String LOCATION = "src/main/resources/db/migration";

    private static Flyway flyway(String target) {
        return Flyway.configure().dataSource(System.getenv("AGENT_DB_URL"), System.getenv("AGENT_DB_USERNAME"),
                        System.getenv("AGENT_DB_PASSWORD"))
                .locations("filesystem:" + LOCATION).target(target).load();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !("7".equals(args[0]) || "8".equals(args[0]))) {
            throw new IllegalArgumentException("指定目标版本 7 或 8");
        }
        var target = flyway(args[0]);
        var current = target.info().current();
        int version = current == null ? 0 : Integer.parseInt(current.getVersion().getVersion());
        if ("7".equals(args[0]) && (version == 5 || version == 6)) {
            if (version == 5) {
                flyway("6").migrate();
            }
            int batch = Integer.getInteger("turn.batchSize", 500);
            if (batch < 1 || batch > 10000) {
                throw new IllegalArgumentException("turn.batchSize 应在 1 至 10000 范围内");
            }
            // V7 的两条幂等 DML 是唯一回填规则。按主键窗口预执行，Flyway 最后查漏并登记版本。
            String[] steps = Files.readString(Path.of(LOCATION, "V7__backfill_turn_requests.sql"))
                    .strip().split(";\\s*");
            if (steps.length != 2) {
                throw new IllegalStateException("请核对 V7 回填语句");
            }
            try (var db = target.getConfiguration().getDataSource().getConnection()) {
                db.setAutoCommit(true);
                backfillTurns(db, steps[0], batch);
                backfillKeys(db, steps[1], batch);
            }
        } else if (!"8".equals(args[0]) || version != 7) {
            throw new IllegalStateException("仅允许 V5/V6 升级到 V7，或对账后从 V7 升级到 V8");
        }
        target.migrate();
        target.validate();
    }

    private static void backfillTurns(Connection db, String sql, int batch) throws SQLException {
        long last = 0;
        try (var page = db.prepareStatement("SELECT id FROM turn WHERE id>? ORDER BY id LIMIT ?");
             var apply = db.prepareStatement(sql + " AND id>? AND id<=?")) {
            while (true) {
                page.setLong(1, last);
                page.setInt(2, batch);
                apply.setLong(1, last);
                try (var rows = page.executeQuery()) {
                    if (!rows.next()) return;
                    do {
                        last = rows.getLong(1);
                    } while (rows.next());
                }
                apply.setLong(2, last);
                apply.executeUpdate();
            }
        }
    }

    private static void backfillKeys(Connection db, String sql, int batch) throws SQLException {
        String user = "";
        String key = "";
        try (var page = db.prepareStatement("SELECT user_id,request_id FROM agent_question_request "
                    + "WHERE (user_id,request_id)>(?,?) ORDER BY user_id,request_id LIMIT ?");
             var apply = db.prepareStatement(sql + " AND (b.user_id,b.request_id)>(?,?) "
                    + "AND (b.user_id,b.request_id)<=(?,?)")) {
            while (true) {
                page.setString(1, user);
                page.setString(2, key);
                page.setInt(3, batch);
                apply.setString(1, user);
                apply.setString(2, key);
                try (var rows = page.executeQuery()) {
                    if (!rows.next()) return;
                    do {
                        user = rows.getString(1);
                        key = rows.getString(2);
                    } while (rows.next());
                }
                apply.setString(3, user);
                apply.setString(4, key);
                apply.executeUpdate();
            }
        }
    }
}
