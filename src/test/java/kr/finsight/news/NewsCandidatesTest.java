package kr.finsight.news;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import kr.finsight.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
class NewsCandidatesTest {
    @TempDir Path files;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;
    @Autowired TransactionTemplate transactions;

    @Test
    @Transactional
    void morningEditionSchedulesOnceAndRetainsThePublishedRevisionInHistory() {
        var date = java.time.LocalDate.now(NewsEditorial.KST).plusDays(1);
        var morning = date.atTime(7, 0).atZone(NewsEditorial.KST).toOffsetDateTime();
        var source = "https://www.hankyung.com/article/993456";
        var type = kr.finsight.diagnosis.YfsiScoring.Pressure.DEBT;
        db.sql("INSERT INTO admin_account(id,email,name,status) VALUES(gen_random_uuid(),'editor@example.test','편집자','INVITED')").update();
        var candidates = org.mockito.Mockito.mock(NewsCandidates.class);
        var suggestions = org.mockito.Mockito.mock(NewsDraftSuggestions.class);
        var item = new NewsCandidates.Candidate(source, "제목", OffsetDateTime.now().minusHours(1), morning, "한국경제", "자료 본문");
        org.mockito.Mockito.when(candidates.inbox()).thenReturn(new NewsCandidates.Inbox(List.of(item),
                new NewsCandidates.Collection("COMPLETED",1,null,morning,1,null), List.of()));
        org.mockito.Mockito.when(suggestions.suggest(source)).thenReturn(
                new NewsDraftSuggestions.Suggestion("제목","요약","관련 이유","작은 행동",List.of(type)));
        var editorial = new NewsEditorial(db,json,org.mockito.Mockito.mock(kr.finsight.notification.DiscordOutbox.class),
                org.mockito.Mockito.mock(kr.finsight.media.MediaStore.class));
        var worker = new MorningNewsEdition(candidates,suggestions,editorial,db,transactions);
        worker.prepare(morning);
        worker.prepare(morning.plusMinutes(1));
        org.mockito.Mockito.verify(suggestions).suggest(source);
        var entry = editorial.editionHistory(1).stream().filter(r -> r.date().equals(date)).findFirst().orElseThrow();
        assertEquals("SCHEDULED", entry.status());
        assertEquals("SCHEDULED", entry.preparation());
        var scheduled = editorial.lookup(entry.articleId(),entry.revision());
        assertEquals(morning.plusHours(1).toInstant(), scheduled.startsAt().toInstant());
        var due = new NewsEditorial.Due(entry.articleId(),entry.revision());
        assertNull(editorial.processPublication(due));
        db.sql("UPDATE news_revision SET starts_at=now()-interval '1 minute' WHERE article_id=:id")
                .param("id",entry.articleId()).update();
        assertEquals("PUBLISHED", editorial.processPublication(due).article().status());
        assertEquals("PUBLISHED", editorial.editionHistory(1).stream()
                .filter(r -> r.date().equals(date)).findFirst().orElseThrow().status());
    }

    @Test
    @Transactional
    void morningCollectionValidatesTimeAndSourceAndKeepsCandidatesOutOfEditorialUntilSelected() throws Exception {
        var time = OffsetDateTime.parse("2026-11-09T07:00:00+09:00");
        var file = files.resolve("candidates.json");
        Files.writeString(file, """
                [
                  {"sourceUrl":"https://hankyung.com/article/930001/?utm_source=test","title":"최근 기사","articlePublishedAt":"2026-11-09T06:00:00+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930001#link","title":"같은 기사","articlePublishedAt":"2026-11-09T05:00:00+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930002","title":"72시간 경계","articlePublishedAt":"2026-11-06T07:00:00+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930003","title":"오래된 기사","articlePublishedAt":"2026-11-06T06:59:59+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930004","title":"미래 기사","articlePublishedAt":"2026-11-09T07:00:01+09:00"},
                  {"sourceUrl":"https://127.0.0.1/article/930005","title":"내부 주소","articlePublishedAt":"2026-11-09T06:00:00+09:00"},
                  {"sourceUrl":"https://hankyung.com@host.example/article/930006","title":"다른 주소","articlePublishedAt":"2026-11-09T06:00:00+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930007","title":"<script>","articlePublishedAt":"2026-11-09T06:00:00+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930008","title":"발행 시각 없음","articlePublishedAt":"invalid"},
                  {"sourceUrl":"https://www.hankyung.com/article/930009","title":"24시간 경계","articlePublishedAt":"2026-11-08T07:00:00+09:00"},
                  {"sourceUrl":"https://www.hankyung.com/article/930010","title":"24시간 지난 후보","articlePublishedAt":"2026-11-08T06:59:59+09:00"}
                ]
                """);
        var reads = new AtomicInteger();
        var source = new LocalNewsCandidateSource(file.toString(), json);
        var collector = new NewsCandidates(db, () -> { reads.incrementAndGet(); return source.read(); }, transactions);
        collector.collect(time.minusSeconds(1));
        collector.collect(time);
        collector.collect(time.plusMinutes(2));
        collector.collect(time.plusHours(1));
        assertEquals(1, reads.get());
        assertEquals(List.of("최근 기사", "24시간 경계", "24시간 지난 후보", "72시간 경계"),
                collector.available(time).stream().map(NewsCandidates.Candidate::title).toList());
        assertEquals(List.of("https://www.hankyung.com/article/930001", "https://www.hankyung.com/article/930009",
                        "https://www.hankyung.com/article/930010", "https://www.hankyung.com/article/930002"),
                collector.available(time).stream().map(NewsCandidates.Candidate::sourceUrl).toList());
        assertEquals(4, db.sql("SELECT accepted_count FROM news_candidate_collection WHERE collection_date=:date")
                .param("date", time.toLocalDate()).query(Integer.class).single());
        assertEquals(0, db.sql("""
                SELECT count(*) FROM news_article WHERE source_url IN (SELECT source_url FROM news_candidate)
                """).query(Integer.class).single());
        db.sql("""
                INSERT INTO news_article(id,source_url) VALUES (gen_random_uuid(),'https://www.hankyung.com/article/930001')
                """).update();
        assertEquals(List.of("24시간 경계", "24시간 지난 후보"),
                collector.available(time.plusSeconds(1)).stream().map(NewsCandidates.Candidate::title).toList());
    }

    @Test
    @Transactional
    void retriesUnavailableSourceWithinMorningAndDoesNotRetryCompletedCollection() throws Exception {
        var time = OffsetDateTime.parse("2026-11-10T07:00:00+09:00");
        var file = files.resolve("later.json");
        var collector = new NewsCandidates(db, new LocalNewsCandidateSource(file.toString(), json), transactions);
        collector.collect(time);
        collector.collect(time.plusMinutes(1));
        collector.collect(time.plusMinutes(6));
        assertEquals(time.plusMinutes(21).toInstant(), db.sql("""
                SELECT next_run_at FROM news_candidate_collection WHERE collection_date=:date AND attempts=3
                """).param("date", time.toLocalDate()).query(OffsetDateTime.class).single().toInstant());
        Files.writeString(file, "[]");
        collector.collect(time.plusMinutes(20));
        assertEquals("QUEUED", status(time));
        collector.collect(time.plusMinutes(21));
        assertEquals("COMPLETED", status(time));
        Files.delete(file);
        collector.collect(time.plusMinutes(22));
        assertEquals("COMPLETED", status(time));
        collector.collect(time.plusDays(1).plusMinutes(59));
        assertEquals("FAILED", status(time.plusDays(1)));
    }

    private String status(OffsetDateTime time) {
        return db.sql("SELECT status FROM news_candidate_collection WHERE collection_date=:date")
                .param("date", time.toLocalDate()).query(String.class).single();
    }
}
