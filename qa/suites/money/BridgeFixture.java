import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** QA-only isolated MONEY tables. Never mutates public history or domain rows. */
class BridgeFixture {
 public static void main(String[] args) throws Exception {
  String action=args[0],schema=args[1];
  if(!schema.matches("qa_money_bridge_[a-f0-9]{20}")||!Set.of("create","drop").contains(action))throw new IllegalArgumentException("Fixture identity rejected");
  Properties p=new Properties();p.setProperty("user",System.getenv("DEV_DB_USERNAME"));p.setProperty("password",System.getenv("DEV_DB_PASSWORD"));p.setProperty("connectTimeout","15");p.setProperty("socketTimeout","30");
  try(Connection c=DriverManager.getConnection(System.getenv("DEV_DB_URL"),p)) {
   c.setAutoCommit(false);
   try(Statement s=c.createStatement()) {
    s.execute("set local lock_timeout='5s'");s.execute("set local statement_timeout='30s'");
    if(action.equals("create")) {
     s.execute("create schema "+schema);
     s.execute("comment on schema "+schema+" is 'pos-central-qa-money-bridge-owned'");
     // All MONEY tables are created here, so enabled scheduling cannot see shared MONEY.
     s.execute("set local search_path="+schema+",public");
     for(String file:List.of("V50__money_core_ledger.sql","V54__money_processing_schedule.sql","V55__money_v1_product.sql","V56__money_bridge_credentials.sql","V58__money_web_v1_1.sql","V59__money_financial_core.sql"))
      s.execute(Files.readString(Path.of("src/main/resources/db/migration",file)));
     s.execute(Files.readString(Path.of("src/main/resources/db/migration/V60__money_bookkeeping_review_rules.sql")));
     s.execute(Files.readString(Path.of("src/main/resources/db/migration/V62__money_category_hierarchy.sql")));
     s.execute(Files.readString(Path.of("src/main/resources/db/migration/V65__money_mobile_funds.sql")));
     s.execute(Files.readString(Path.of("src/main/resources/db/migration/V143__money_verified_mask_aliases.sql")));
    } else {
     try(PreparedStatement q=c.prepareStatement("select obj_description(oid,'pg_namespace') from pg_namespace where nspname=?")) {
      q.setString(1,schema);try(ResultSet r=q.executeQuery()) {
       if(!r.next()){System.out.println("QA_BRIDGE_SCHEMA_ABSENT");return;}
       if(!"pos-central-qa-money-bridge-owned".equals(r.getString(1)))throw new IllegalStateException("Schema ownership mismatch");
      }
     }
     s.execute("set local search_path="+schema+",public");
     try(ResultSet r=s.executeQuery("select count(*) from money_transactions")){r.next();if(r.getLong(1)!=0)throw new IllegalStateException("Unexpected QA ledger entries; preserve evidence");}
     // Explicit owned tables with RESTRICT: external dependencies block cleanup.
     s.execute("drop table if exists "+schema+".money_account_mask_aliases restrict");
     for(String table:List.of("money_mobile_settings","money_review_decisions","money_meaning_audit","money_rule_projections","money_tracking_accounts","money_tracking_settings","money_bookkeeping_overrides","money_corrections","money_category_rules","money_transaction_sources","money_parse_attempts","money_raw_notifications","money_transactions","money_balance_checkpoints","money_loans","money_categories","money_accounts","money_bridge_enrollments","money_bridge_devices"))
      s.execute("drop table if exists "+schema+"."+table+" restrict");
     s.execute("drop function if exists "+schema+".money_category_hierarchy_guard() restrict");s.execute("drop function if exists "+schema+".money_account_default_fund() restrict");
     s.execute("drop schema "+schema+" restrict");
    }
    c.commit();System.out.println("QA_BRIDGE_SCHEMA_"+action.toUpperCase()+"=PASS");
   }
  }
 }
}
