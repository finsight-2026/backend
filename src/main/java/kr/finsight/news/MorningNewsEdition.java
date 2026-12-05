package kr.finsight.news;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;
import kr.finsight.diagnosis.YfsiScoring.Pressure;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("local")
class MorningNewsEdition {
    static final UUID ACTOR = UUID.fromString("7c662931-7039-49c4-b6a9-fbe45d927524");
    private final NewsCandidates candidates;
    private final NewsDraftSuggestions suggestions;
    private final NewsEditorial editorial;
    private final JdbcClient db;
    private final TransactionTemplate transactions;

    MorningNewsEdition(NewsCandidates candidates, NewsDraftSuggestions suggestions, NewsEditorial editorial,
                       JdbcClient db, TransactionTemplate transactions) {
        this.candidates = candidates;
        this.suggestions = suggestions;
        this.editorial = editorial;
        this.db = db;
        this.transactions = transactions;
    }

    @Scheduled(cron = "5 * 7 * * *", zone = "Asia/Seoul")
    void prepare() {
        prepare(OffsetDateTime.now(NewsEditorial.KST));
    }

    void prepare(OffsetDateTime now) {
        var date = now.toLocalDate();
        // Claim durably before calling external services. An interrupted worker can be retried.
        int claimed = db.sql("""
                INSERT INTO news_morning_run(edition_date,state,attempts) VALUES (:date,'PREPARING',1)
                ON CONFLICT (edition_date) DO UPDATE SET state='PREPARING',updated_at=now(),attempts=news_morning_run.attempts+1
                WHERE news_morning_run.state IN ('WAITING','FAILED') OR
                    (news_morning_run.state='PREPARING' AND news_morning_run.updated_at<now()-interval '3 minutes')
                """).param("date", date).update();
        if (claimed == 0) return;
        try {
            var inbox = candidates.inbox();
            if (inbox.collection() == null || !"COMPLETED".equals(inbox.collection().status())) {
                finish(date, inbox.collection() != null && "FAILED".equals(inbox.collection().status()) ? "FAILED" : "WAITING");
                return;
            }
            var drafts = new ArrayList<NewsEditorial.Draft>();
            for (var item : inbox.items()) {
                if (item.facts() == null) continue;
                try {
                    var suggestion = suggestions.suggest(item.sourceUrl());
                    drafts.add(new NewsEditorial.Draft(item.sourceUrl(), suggestion.title(), suggestion.summary(),
                            item.facts(), suggestion.reason(), suggestion.action(), item.articlePublishedAt(), suggestion.types()));
                } catch (org.springframework.web.server.ResponseStatusException failure) {
                    if (drafts.isEmpty()) throw failure;
                    break;
                }
                if (drafts.size() == 3) break;
            }
            transactions.executeWithoutResult(tx -> schedule(date, drafts));
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(getClass()).warn("오전 뉴스 편성 실패 {}", date, failure);
            finish(date, "FAILED");
        }
    }

    private void schedule(LocalDate date, List<NewsEditorial.Draft> drafts) {
        if (drafts.isEmpty()) {
            finish(date, "EMPTY");
            return;
        }
        var slots = new EnumMap<Pressure, List<NewsEditorial.EditionSlot>>(Pressure.class);
        var start = date.atTime(LocalTime.of(8, 0)).atZone(NewsEditorial.KST).toOffsetDateTime();
        // Create the non-interactive identity only after the first administrator has been provisioned.
        db.sql("""
                INSERT INTO admin_account(id,email,name,status)
                SELECT :id,'morning-edition@system.invalid','자동 뉴스 편성','SUSPENDED'
                WHERE EXISTS (SELECT 1 FROM admin_account WHERE id<>:id)
                ON CONFLICT(id) DO NOTHING
                """).param("id", ACTOR).update();
        for (var draft : drafts) {
            var types = draft.types().stream().filter(type -> editorial.editionOptions(date, type).version() == 0).toList();
            if (types.isEmpty()) continue;
            var article = editorial.draft(ACTOR, null, draft);
            for (var action : List.of(NewsEditorial.Action.SUBMIT, NewsEditorial.Action.APPROVE, NewsEditorial.Action.SCHEDULE)) {
                var change = new NewsEditorial.Change(action, article.version(), "공공자료 기반 일일 브리핑 자동 편성",
                        action == NewsEditorial.Action.SCHEDULE ? start : null, null);
                article = editorial.transition(ACTOR, article.id(), article.revision(), change);
            }
            for (var type : types) {
                var entries = slots.computeIfAbsent(type, ignored -> new ArrayList<>());
                entries.add(new NewsEditorial.EditionSlot(entries.size() + 1, article.id(), article.revision()));
            }
        }
        slots.forEach((type, entries) -> editorial.edition(date, type, entries, 0L));
        finish(date, slots.isEmpty() ? "SKIPPED" : "SCHEDULED");
    }

    private void finish(LocalDate date, String state) {
        db.sql("UPDATE news_morning_run SET state=:state,updated_at=now() WHERE edition_date=:date")
                .param("date", date).param("state", state).update();
    }
}
