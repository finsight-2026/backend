package kr.finsight.news;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.HttpURLConnection;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;
import org.w3c.dom.Element;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
@Primary
@Profile("local")
class PublicNewsCandidateSource implements NewsCandidateSource {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(PublicNewsCandidateSource.class);
    private static final DateTimeFormatter BASIC_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final String MYHOME = "https://apis.data.go.kr/1613000/HWSPR02/rsdtRcritNtcList";
    private static final String LH_NOTICES = "https://apis.data.go.kr/B552555/lhLeaseNoticeInfo1/lhLeaseNoticeInfo1";
    private static final DateTimeFormatter LH_DATE = DateTimeFormatter.ofPattern("uuuu.MM.dd");
    private static final String KOSIS = "https://kosis.kr/openapi/Param/statisticsParameterData.do";
    private static final Map<String, String> FEEDS = Map.of(
            "BOK", "https://www.bok.or.kr/portal/bbs/B0000552/news.rss?menuNo=200690",
            "MOEL", "https://www.moel.go.kr/rss/policy.do",
            "MOHW", "https://www.mohw.go.kr/rss/board.es?mid=a10503000000&bid=0027&info");
    private final LocalNewsCandidateSource local;
    private final JsonMapper json;
    private final boolean enabled;
    private final String dataKey;
    private final String lhKey;
    private final String kosisKey;
    private final String ecosKey;

    PublicNewsCandidateSource(LocalNewsCandidateSource local, JsonMapper json,
            @Value("${FINSIGHT_NEWS_PUBLIC_ENABLED:false}") boolean enabled,
            @Value("${FINSIGHT_NEWS_DATA_GO_KR_KEY:}") String dataKey,
            @Value("${FINSIGHT_NEWS_LH_KEY:}") String lhKey,
            @Value("${FINSIGHT_NEWS_KOSIS_KEY:}") String kosisKey,
            @Value("${FINSIGHT_NEWS_ECOS_KEY:}") String ecosKey) {
        this.local = local;
        this.json = json;
        this.enabled = enabled;
        this.dataKey = dataKey;
        this.lhKey = lhKey;
        this.kosisKey = kosisKey;
        this.ecosKey = ecosKey;
    }

    @Override
    public Optional<List<Item>> read() throws IOException {
        return snapshot(OffsetDateTime.now(NewsEditorial.KST)).map(Snapshot::items);
    }

    @Override
    public Optional<Snapshot> snapshot(OffsetDateTime now) throws IOException {
        if (!enabled) return local.snapshot(now);
        var providers = new LinkedHashMap<String, Provider>();
        FEEDS.forEach((name, url) -> providers.put(name, () -> rss(url)));
        if (!dataKey.isBlank()) providers.put("MYHOME", () -> housing(now));
        if (!lhKey.isBlank()) providers.put("LH", () -> lhHousing(now.toLocalDate()));
        if (!kosisKey.isBlank()) {
            providers.put("KOSIS_CPI", () -> statistic("DT_1J22003", "T", "T10", "전국 소비자물가지수"));
            providers.put("KOSIS_LABOR", () -> statistic("DT_1DA7001S", "T80", "0", "전국 실업률"));
        }
        if (!ecosKey.isBlank()) providers.put("ECOS", () -> baseRate(now.toLocalDate()));

        var items = new ArrayList<Item>();
        int failures = 0;
        for (var provider : providers.entrySet()) {
            try {
                items.addAll(provider.getValue().read());
            } catch (IOException | tools.jackson.core.JacksonException failure) {
                failures++;
                // Provider exception messages can include request URLs and credentials.
                LOG.warn("뉴스 후보 수집 실패 ({})", provider.getKey());
            }
        }
        if (failures == providers.size()) throw new IOException("공공자료 소스에서 응답을 받지 못했습니다.");
        return Optional.of(new Snapshot(List.copyOf(items), failures > 0));
    }

    private List<Item> housing(OffsetDateTime now) throws IOException {
        var result = new LinkedHashMap<String, Item>();
        for (int page = 1; page <= 6; page++) {
            var response = json.readTree(fetch(query(MYHOME, Map.of(
                    "serviceKey", dataKey, "numOfRows", 50, "pageNo", page)))).path("response");
            var code = field(response.path("header"), "resultCode");
            if (!"00".equals(code) && !"0".equals(code)) throw new IOException("마이홈 응답 오류");
            var body = response.path("body");
            var rows = body.path("item");
            for (var row : rows) {
                var announcement = field(row, "pblancNm");
                var published = date(field(row, "rcritPblancDe"), BASIC_DATE);
                var end = date(field(row, "endDe"), BASIC_DATE);
                if (published == null || published.isAfter(now.toLocalDate())
                        || published.isBefore(now.toLocalDate().minusDays(3))
                        || end == null || end.isBefore(now.toLocalDate())
                        || !youthHousing(announcement)) continue;
                var original = field(row, "url");
                var myhome = field(row, "pcUrl").replaceFirst("&houseSn=[0-9]+$", "");
                var url = original.startsWith("https://apply.lh.or.kr/") ? original : myhome;
                if (url.isBlank()) continue;
                var start = date(field(row, "beginDe"), BASIC_DATE);
                var facts = "지역 %s %s · 공급 유형 %s · 접수 %s ~ %s"
                        .formatted(field(row, "brtcNm"), field(row, "signguNm"), field(row, "suplyTyNm"),
                                start == null ? "원문 확인" : start.toString(), end);
                result.putIfAbsent(url, new Item(url, announcement, atStart(published), facts));
            }
            if (body.path("totalCount").asInt(0) <= page * 50) break;
        }
        return List.copyOf(result.values());
    }

    private List<Item> lhHousing(LocalDate today) throws IOException {
        var items = new ArrayList<Item>();
        for (var category : List.of("06", "13")) {
            var response = json.readTree(fetch(query(LH_NOTICES, Map.of(
                    "serviceKey", lhKey, "PG_SZ", 50, "PAGE", 1, "UPP_AIS_TP_CD", category,
                    "PAN_ST_DT", today.minusDays(3).format(BASIC_DATE), "PAN_ED_DT", today.format(BASIC_DATE)))));
            if (!response.isArray()) throw new IOException("LH 공고 응답 오류");
            var rows = response.path(1).path("dsList");
            if (!rows.isArray()) {
                var header = response.path(1).path("resHeader").path(0);
                if ("Y".equals(field(header, "SS_CODE"))) continue;
                throw new IOException("LH 공고 목록 응답 오류");
            }
            for (var row : rows) {
                var title = field(row, "PAN_NM");
                var url = field(row, "DTL_URL");
                var published = date(field(row, "PAN_NT_ST_DT"), LH_DATE);
                var closes = date(field(row, "CLSG_DT"), LH_DATE);
                var status = field(row, "PAN_SS");
                if (!youthHousing(title) || url.isBlank() || published == null || closes == null
                        || published.isAfter(today) || closes.isBefore(today)
                        || !(status.equals("공고중") || status.equals("접수중"))) continue;
                var facts = "지역 %s · 공급 유형 %s · 공고 상태 %s · 공고 마감 %s (세부 접수 일정은 원문 확인)"
                        .formatted(field(row, "CNP_CD_NM"), field(row, "AIS_TP_CD_NM"), status, closes);
                items.add(new Item(url, title, atStart(published), facts));
            }
        }
        return List.copyOf(items);
    }

    private static boolean youthHousing(String title) {
        return title.matches(".*(청년|행복주택|기숙사형|대학생|신혼).*");
    }

    private List<Item> statistic(String table, String item, String category, String title) throws IOException {
        var rows = json.readTree(fetch(query(KOSIS, Map.of("method", "getList", "apiKey", kosisKey,
                "orgId", "101", "tblId", table, "itmId", item, "objL1", category, "format", "json",
                "jsonVD", "Y", "prdSe", "M", "newEstPrdCnt", 2))));
        if (!rows.isArray()) throw new IOException("KOSIS 응답 오류");
        var latest = new ArrayList<JsonNode>();
        rows.forEach(latest::add);
        latest.sort(Comparator.comparing((JsonNode node) -> field(node, "PRD_DE")).reversed());
        if (latest.isEmpty()) return List.of();
        var row = latest.getFirst();
        var month = field(row, "PRD_DE");
        var update = date(field(row, "LST_CHN_DE"), DateTimeFormatter.ISO_LOCAL_DATE);
        var value = field(row, "DT");
        if (update == null || !month.matches("[0-9]{6}") || !numeric(value)) return List.of();
        var url = "https://kosis.kr/statHtml/statHtml.do?orgId=101&tblId=" + table
                + "&startPrdDe=" + month + "&endPrdDe=" + month;
        return List.of(new Item(url, title + " " + month.substring(0, 4) + "년 " + month.substring(4) + "월",
                atStart(update), "기준월 %s · %s %s (통계표 갱신일 %s)"
                        .formatted(month, value, field(row, "UNIT_NM"), update)));
    }

    private List<Item> baseRate(LocalDate day) throws IOException {
        var url = UriComponentsBuilder.fromUriString("https://ecos.bok.or.kr/api/StatisticSearch")
                .pathSegment(ecosKey, "json", "kr", "1", "20", "722Y001", "D",
                        day.minusDays(14).format(BASIC_DATE), day.format(BASIC_DATE), "0101000")
                .build().encode().toUri();
        var rows = json.readTree(fetch(url)).path("StatisticSearch").path("row");
        if (!rows.isArray()) throw new IOException("ECOS 응답 오류");
        var ordered = new ArrayList<JsonNode>();
        rows.forEach(ordered::add);
        ordered.sort(Comparator.comparing(row -> field(row, "TIME")));
        Item lastChange = null;
        String previous = null;
        for (var row : ordered) {
            var value = field(row, "DATA_VALUE");
            var date = date(field(row, "TIME"), BASIC_DATE);
            if (!numeric(value) || date == null) continue;
            if (previous != null && new java.math.BigDecimal(previous).compareTo(new java.math.BigDecimal(value)) != 0) {
                lastChange = new Item("https://www.bok.or.kr/portal/singl/baseRate/list.do?dataSeCd=01&menuNo=200643&date="
                        + date.format(BASIC_DATE), "한국은행 기준금리 변동", atStart(date),
                        "기준일 %s · 연 %s%% → 연 %s%%".formatted(date, previous, value));
            }
            previous = value;
        }
        return lastChange == null ? List.of() : List.of(lastChange);
    }

    private List<Item> rss(String url) throws IOException {
        var payload = fetch(URI.create(url));
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(payload));
            if (!"rss".equals(doc.getDocumentElement().getTagName())) throw new IOException("RSS 응답 오류");
            var rows = doc.getElementsByTagName("item");
            var items = new ArrayList<Item>();
            for (int i = 0; i < rows.getLength(); i++) {
                var row = (Element) rows.item(i);
                var title = xml(row, "title").replaceAll("\\s+", " ").strip();
                if (!title.matches(".*(금리|대출|고용|청년|취업|임금|물가|복지|의료비|지원|경제전망|가계).*")
                        || title.matches(".*(채용공고|입찰공고|콘퍼런스|컨퍼런스|박람회).*")) continue;
                var published = rssDate(xml(row, "pubDate"), xml(row, "dc:date"));
                if (published != null) items.add(new Item(xml(row, "link"), title, published));
            }
            return items;
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException error) {
            throw new IOException("RSS 응답 오류");
        }
    }

    private byte[] fetch(URI url) throws IOException {
        var connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setConnectTimeout(4000);
        connection.setReadTimeout(7000);
        connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("공공자료 HTTP 오류");
            try (var input = connection.getInputStream()) {
                var bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IOException("공공자료 응답 크기 초과");
                return bytes;
            }
        } finally {
            connection.disconnect();
        }
    }

    private static URI query(String url, Map<String, ?> parameters) {
        var builder = UriComponentsBuilder.fromUriString(url);
        var variables = new LinkedHashMap<String, Object>();
        parameters.forEach((key, value) -> {
            builder.queryParam(key, "{" + key + "}");
            variables.put(key, value);
        });
        return builder.encode().buildAndExpand(variables).toUri();
    }

    private static String field(JsonNode row, String key) {
        return row.path(key).asText("").strip();
    }

    private static String xml(Element item, String key) {
        var nodes = item.getElementsByTagName(key);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().strip();
    }

    private static OffsetDateTime rssDate(String rfc, String local) {
        try {
            if (!rfc.isBlank()) return OffsetDateTime.parse(rfc, DateTimeFormatter.RFC_1123_DATE_TIME);
            return LocalDateTime.parse(local, DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss"))
                    .atZone(NewsEditorial.KST).toOffsetDateTime();
        } catch (DateTimeParseException failure) {
            return null;
        }
    }

    private static LocalDate date(String value, DateTimeFormatter format) {
        try {
            return LocalDate.parse(value, format);
        } catch (DateTimeParseException failure) {
            return null;
        }
    }

    private static OffsetDateTime atStart(LocalDate date) {
        return date.atStartOfDay(NewsEditorial.KST).toOffsetDateTime();
    }

    private static boolean numeric(String value) {
        return value.matches("-?[0-9]+(\\.[0-9]+)?");
    }

    @FunctionalInterface
    private interface Provider {
        List<Item> read() throws IOException;
    }
}
