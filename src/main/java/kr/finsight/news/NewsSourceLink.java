package kr.finsight.news;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

record NewsSourceLink(String url, String name) {
    static NewsSourceLink parse(String value) {
        if (value == null || value.length() > 300) throw invalid();
        try {
            var uri = URI.create(value.strip());
            var host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getUserInfo() != null
                    || uri.getPort() != -1 || uri.getRawPath().isBlank() || uri.getRawPath().contains("%")
                    || !uri.normalize().getRawPath().equals(uri.getRawPath())) throw invalid();
            host = host.toLowerCase(Locale.ROOT);
            var path = uri.getRawPath();
            if (Set.of("hankyung.com", "www.hankyung.com").contains(host)) {
                if (!path.matches("/article/[0-9]+/?")) throw invalid();
                return new NewsSourceLink("https://www.hankyung.com" + path.replaceFirst("/$", ""), "한국경제");
            }
            var source = switch (host) {
                case "apply.lh.or.kr" -> "한국토지주택공사";
                case "www.myhome.go.kr", "m.myhome.go.kr", "www.molit.go.kr", "molit.go.kr" -> "국토교통부";
                case "www.bok.or.kr", "ecos.bok.or.kr" -> "한국은행";
                case "kosis.kr" -> "국가통계포털";
                case "www.korea.kr", "korea.kr" -> "대한민국 정책브리핑";
                case "www.fsc.go.kr", "fsc.go.kr" -> "금융위원회";
                case "www.moel.go.kr", "moel.go.kr" -> "고용노동부";
                case "www.mohw.go.kr", "mohw.go.kr" -> "보건복지부";
                case "www.bokjiro.go.kr", "m.bokjiro.go.kr", "bokjiro.go.kr" -> "복지로";
                case "www.youthcenter.go.kr" -> "온통청년";
                default -> throw invalid();
            };
            var query = uri.getRawQuery();
            if (!path.matches("/[A-Za-z0-9_./-]+") || (query != null
                    && !query.matches("[A-Za-z0-9_]+=[A-Za-z0-9_.,-]+(&[A-Za-z0-9_]+=[A-Za-z0-9_.,-]+)*"))) {
                throw invalid();
            }
            return new NewsSourceLink("https://" + host + path + (query == null ? "" : "?" + query), source);
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
    }
}
