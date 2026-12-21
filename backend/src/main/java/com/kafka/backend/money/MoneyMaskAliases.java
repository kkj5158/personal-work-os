package com.kafka.backend.money;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.kafka.backend.money.MoneyTypes.*;

/** Use only the owned side of an immutable parse. Neither the API nor the database
 * accepts a user-supplied mask for an alias. Partial overlap never resolves an account. */
final class MoneyMaskAliases {
    private static final String HINT = """
        case p.direction when 'OUT' then p.candidate->>'sourceAccountHint'
                         when 'IN' then p.candidate->>'destinationAccountHint' end
        """;
    private static final String BINDINGS = """
        from money_account_mask_aliases m
        join money_parse_attempts p on (p.user_id,p.raw_event_id,p.id)=(m.user_id,m.raw_event_id,m.parse_attempt_id)
        where m.revoked_at is null
        """;
    // Both account loading and RAW_ACCOUNT_JOIN use the same correlated subquery.
    static final String ACTIVE_MASKS = "select " + HINT + BINDINGS + """
        and m.user_id=a.user_id and m.account_id=a.id and p.provider=a.provider
        order by m.verified_at,m.id
        """;
    static final String ACCOUNTS = "select a.*,array(" + ACTIVE_MASKS + ") as verified_masks from money_accounts a where a.user_id=?";
    private final JdbcTemplate db;
    private final UUID owner;
    MoneyMaskAliases(JdbcTemplate db,UUID owner) { this.db=db;this.owner=owner; }

    record Change(Long expectedVersion,UUID attemptId,Boolean register,Boolean bankVerified) {}
    record Option(UUID attemptId,String mask,boolean registered,long count) {}

    void lockSource(UUID attemptId) {
        if(db.queryForList("""
            select r.id from money_raw_notifications r join money_parse_attempts p
              on p.user_id=r.user_id and p.raw_event_id=r.id
            where r.user_id=? and p.id=? for update of r
            """,UUID.class,owner,attemptId).isEmpty())
            throw new com.kafka.backend.common.InvalidRequestException("연결할 알림을 다시 선택하세요.");
    }

    List<Option> options(MoneyAccount account,List<MoneyAccount> accounts) {
        var options=new ArrayList<>(db.query("select p.id," + HINT + " as mask " + BINDINGS + """
            and m.user_id=? and m.account_id=? and p.provider=? order by m.verified_at,m.id
            """,(r,n)->new Option(r.getObject("id",UUID.class),r.getString("mask"),true,0),
            owner,account.id(),account.provider()));
        if(account.archived() || account.role()==AccountRole.CASH || account.maskedReference()==null)return options;
        String source=MoneyOrdinaryAdmission.PACKAGES.get(account.provider());
        if(source==null)return options;
        var pending=db.query("""
            with pending as (
              select p.id,r.received_at,
            """ + HINT + """
                as mask
              from money_raw_notifications r
              join lateral (select * from money_parse_attempts t where t.user_id=r.user_id and t.raw_event_id=r.id
                            order by t.created_at desc,t.id desc limit 1) p on true
              where r.user_id=? and r.source_package=? and r.state='REVIEW_REQUIRED'
                and not r.review_deferred and r.processing_reason='ACCOUNT_RESOLUTION_REQUIRED' and r.processing_due_at is null
                and p.status='PARSED' and p.provider=? and p.parser_key=lower(p.provider)||'-push'
                and p.parser_version=any(?) and p.candidate->>'parserVersion'=p.parser_version
                and p.candidate->>'provider'=p.provider and p.candidate->>'direction'=p.direction
                and p.candidate->>'parseStatus'='PARSED' and p.candidate->>'rawEventId'=r.id::text
                and p.amount>0 and p.candidate->>'occurredAt' is not null
                and p.candidate->>'postedAt' is not null and p.candidate->>'timeSource' is not null
                and coalesce(r.raw_payload->>'currency','KRW')='KRW'
                and coalesce(p.candidate->>'currency','KRW')='KRW'
                and coalesce(p.candidate->'evidence'->>'currency','KRW')='KRW'
                and p.candidate->'evidence'->>'shape'='VERIFIED_PUSH_V1'
                and not exists (select 1 from money_transaction_sources s where s.user_id=r.user_id and s.raw_event_id=r.id)
            )
            select distinct on (mask) id,mask,count(*) over(partition by mask) as hits
            from pending where mask is not null order by mask,received_at desc,id desc
            """,(r,n)->new Option(r.getObject("id",UUID.class),r.getString("mask"),false,r.getLong("hits")),
            owner,source,account.provider(),MoneyOrdinaryAdmission.supportedParserVersions(account.provider()).toArray(String[]::new));
        for(var option:pending)if(canOffer(account,accounts,option.mask()))options.add(option);
        return options;
    }

    void requireNoAliasConflict(List<MoneyAccount> accounts,UUID accountId,String provider,String primary,List<String> aliases) {
        boolean conflict=accounts.stream().filter(a->!a.id().equals(accountId)&&a.provider().equals(provider))
            .anyMatch(a->primary!=null&&a.verifiedMasks().contains(primary)||aliases.stream().anyMatch(a::matchesMask));
        MoneyService.require(!conflict,"다른 사용 중·보관 계좌에 같은 마스킹이 등록되어 있습니다.");
    }

    static boolean canOffer(MoneyAccount target,List<MoneyAccount> accounts,String mask) {
        if(target.archived() || target.role()==AccountRole.CASH || target.maskedReference()==null ||
            mask==null || mask.length()>100 || !mask.matches("[0-9*]+(-[0-9*]+)*") ||
            !mask.contains("*") || mask.matches(".*[0-9]{5,}.*") || mask.replaceAll("[^0-9]","").length()<4)return false;
        // An archived identity is still a conflict for a new registration.
        if(accounts.stream().anyMatch(a->a.provider().equals(target.provider()) && a.matchesMask(mask)))return false;
        if(!consistent(target.maskedReference(),mask))return false;
        return target.verifiedMasks().stream().allMatch(existing->consistent(existing,mask));
    }

    private static boolean consistent(String known,String candidate) {
        String a=known.replace("-",""),b=candidate.replace("-","");
        if(a.length()!=b.length() || !a.matches("[0-9*]+") || !a.contains("*"))return false;
        for(int i=0;i<a.length();i++)
            if(a.charAt(i)!='*' && b.charAt(i)!='*' && a.charAt(i)!=b.charAt(i))return false;
        return true;
    }

    int apply(UUID accountId,Option option) {
        if(option.registered())return db.update("""
            update money_account_mask_aliases set revoked_at=now()
            where user_id=? and account_id=? and parse_attempt_id=? and revoked_at is null
            """,owner,accountId,option.attemptId());
        return db.update("""
            insert into money_account_mask_aliases(id,user_id,account_id,parse_attempt_id,raw_event_id)
            select ?,user_id,?,id,raw_event_id from money_parse_attempts where user_id=? and id=?
            """,UUID.randomUUID(),accountId,owner,option.attemptId());
    }
}
