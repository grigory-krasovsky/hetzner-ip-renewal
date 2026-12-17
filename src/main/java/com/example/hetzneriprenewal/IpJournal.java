package com.example.hetzneriprenewal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/* Claude: Журнал IP, которые Hetzner выдавал и бот удалял. Hetzner сначала выдаёт проекту IP, которые тот уже держал,
   и только потом свежие. Гипотеза: удалённый IP остаётся в этом резерве какой-то срок после удаления, а каждый подбор,
   удаляя выданные IP заново, этот срок продлевает. Журнал записывает, через сколько часов после удаления IP вернулся
   или пропал, и по этим данным оценивает срок. Если IP возвращается позже, чем другие пропадали, гипотеза о сроке
   не подтверждается.
   Файл — CSV с разделителем «;»: время;событие;ip;часов после удаления;примечание. События: удалён — бот удалил IP;
   вернулся — Hetzner снова выдал заблокированный IP; свежий — выдал незаблокированный; пропал — подбор дошёл до
   свежего IP, а удалённый ботом IP так и не вернулся; привязан — запасной IP привязан к серверу. */
@Component
public class IpJournal {

    private static final Logger log = LoggerFactory.getLogger(IpJournal.class);

    private static final String HEADER = "время;событие;ip;часов после удаления;примечание";
    private static final String DELETED = "удалён";
    private static final String RETURNED = "вернулся";
    private static final String FRESH = "свежий";
    private static final String DROPPED = "пропал";
    private static final String ASSIGNED = "привязан";

    private final Path file;
    // Claude: IP, которые бот удалил и которые, по гипотезе, ещё в резерве Hetzner, — со временем удаления
    private final Map<String, Instant> reserve = new HashMap<>();
    // Claude: IP, которые не вернулись при подборе, — со временем удаления: если Hetzner всё же выдаст такой, видно, через сколько
    private final Map<String, Instant> dropped = new HashMap<>();
    // Claude: самый долгий срок после удаления, через который IP вернулся, и самый короткий, через который пропал, — в часах
    private double longestReturn = -1;
    private double shortestDrop = Double.POSITIVE_INFINITY;

    public IpJournal(RenewalProperties properties) {
        this.file = Path.of(properties.ipJournalFile());
        load();
    }

    public synchronized void deleted(String ip, String reason) {
        Instant now = Instant.now();
        reserve.put(ip, now);
        dropped.remove(ip);
        append(now, DELETED, ip, null, reason);
    }

    public synchronized void assigned(String ip) {
        append(Instant.now(), ASSIGNED, ip, null, "запасной IP привязан к серверу");
    }

    // Claude: kind — что за подбор, для журнала и лога: подбор запасных IP или смена IP
    public Walk startWalk(String kind) {
        return new Walk(kind);
    }

    public synchronized String estimate() {
        boolean low = longestReturn >= 0;
        boolean high = shortestDrop < Double.POSITIVE_INFINITY;
        if (low && high && longestReturn >= shortestDrop) {
            return "журнал противоречит гипотезе о сроке: IP возвращались и через %d ч после удаления, а пропадали уже через %d ч"
                    .formatted((long) Math.floor(longestReturn), (long) Math.ceil(shortestDrop));
        }
        if (low && high) {
            return "удалённый IP держится в нём от %d до %d ч".formatted((long) Math.floor(longestReturn), (long) Math.ceil(shortestDrop));
        }
        if (low) {
            return "удалённый IP держится в нём не меньше %d ч".formatted((long) Math.floor(longestReturn));
        }
        if (high) {
            return "удалённый IP держится в нём меньше %d ч".formatted((long) Math.ceil(shortestDrop));
        }
        return "сколько удалённый IP держится в нём, пока не известно";
    }

    private void load() {
        if (!Files.exists(file)) {
            log.info("Журнала IP {} ещё нет — начинаю новый", file);
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Не удалось прочитать журнал IP {} — оценка резерва Hetzner начнётся заново", file, e);
            return;
        }
        for (String line : lines) {
            String[] parts = line.split(";", -1);
            if (parts.length < 4) {
                continue;
            }
            Instant time;
            try {
                time = OffsetDateTime.parse(parts[0]).toInstant();
            } catch (DateTimeParseException e) {
                // Claude: заголовок или испорченная строка
                continue;
            }
            String ip = parts[2];
            Double hours = parseHours(parts[3]);
            switch (parts[1]) {
                case DELETED -> {
                    reserve.put(ip, time);
                    dropped.remove(ip);
                }
                case RETURNED -> {
                    reserve.remove(ip);
                    dropped.remove(ip);
                    if (hours != null) {
                        longestReturn = Math.max(longestReturn, hours);
                    }
                }
                case DROPPED -> {
                    Instant deletedAt = reserve.remove(ip);
                    dropped.put(ip, deletedAt != null ? deletedAt : time);
                    if (hours != null) {
                        shortestDrop = Math.min(shortestDrop, hours);
                    }
                }
                default -> {
                }
            }
        }
        log.info("Журнал IP: в резерве Hetzner, судя по журналу, {} IP; {}", reserve.size(), estimate());
    }

    private static Double parseHours(String text) {
        try {
            return text.isBlank() ? null : Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // Claude: ошибка записи только логируется: из-за журнала подбор и смена IP не должны падать
    private void append(Instant time, String event, String ip, Double hours, String note) {
        String line = String.join(";",
                OffsetDateTime.ofInstant(time, ZoneId.systemDefault()).truncatedTo(ChronoUnit.SECONDS).toString(),
                event, ip, hours == null ? "" : String.format(Locale.ROOT, "%.1f", hours), note);
        try {
            boolean created = !Files.exists(file);
            if (created && file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, (created ? HEADER + "\n" : "") + line + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.error("Не удалось записать в журнал IP {}: {}", file, line, e);
        }
    }

    private static double hours(Instant from, Instant to) {
        return Duration.between(from, to).toSeconds() / 3600.0;
    }

    private static String describe(String ip, Double hours) {
        return hours == null ? ip + " (в журнале нет)" : "%s (удалён %d ч назад)".formatted(ip, Math.round(hours));
    }

    private static String list(List<String> items) {
        return items.isEmpty() ? "—" : String.join(", ", items);
    }

    /* Claude: Один подбор — IP, которые Hetzner выдал подряд. Первый свежий IP значит, что резерв пройден: IP, которые
       бот удалил до начала подбора и которые так и не вернулись, считаются выпавшими из резерва. IP, удалённые во время
       подбора (смена IP могла пройти между его шагами), не считаются: Hetzner мог их ещё не успеть выдать. */
    public final class Walk {

        private final String kind;
        private final Instant startedAt = Instant.now();
        private final List<String> returned = new ArrayList<>();
        private boolean passed;

        private Walk(String kind) {
            this.kind = kind;
        }

        // Claude: blocked — IP в списке заблокированных, бот его не берёт; freshNote — примечание к свежему IP
        public void issued(String ip, boolean blocked, String freshNote) {
            synchronized (IpJournal.this) {
                Instant now = Instant.now();
                if (!blocked) {
                    append(now, FRESH, ip, null, freshNote);
                    if (!passed) {
                        passed = true;
                        reservePassed(now);
                    }
                    return;
                }
                Instant deletedAt = reserve.remove(ip);
                boolean wasDropped = false;
                if (deletedAt == null) {
                    deletedAt = dropped.remove(ip);
                    wasDropped = deletedAt != null;
                }
                Double hours = deletedAt == null ? null : hours(deletedAt, now);
                if (hours != null) {
                    longestReturn = Math.max(longestReturn, hours);
                }
                if (wasDropped) {
                    log.warn("Hetzner снова выдал IP {}, который считался выпавшим из резерва, — через {} ч после удаления",
                            ip, Math.round(hours));
                }
                returned.add(describe(ip, hours));
                append(now, RETURNED, ip, hours, kind);
            }
        }

        // Claude: вызывается в конце подбора, удачного или нет
        public void finish() {
            synchronized (IpJournal.this) {
                if (!passed && !returned.isEmpty()) {
                    log.info("{}: до свежего IP не дошёл, Hetzner выдал из резерва {} IP: {}", kind, returned.size(), list(returned));
                }
            }
        }

        private void reservePassed(Instant now) {
            List<String> gone = new ArrayList<>();
            for (Iterator<Map.Entry<String, Instant>> it = reserve.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Instant> entry = it.next();
                if (!entry.getValue().isBefore(startedAt)) {
                    continue;
                }
                double hours = hours(entry.getValue(), now);
                shortestDrop = Math.min(shortestDrop, hours);
                dropped.put(entry.getKey(), entry.getValue());
                gone.add(describe(entry.getKey(), hours));
                append(now, DROPPED, entry.getKey(), hours, kind);
                it.remove();
            }
            log.info("{}: резерв Hetzner пройден. Вернулись {}: {}. Пропали {}: {}. Резерв Hetzner: {}",
                    kind, returned.size(), list(returned), gone.size(), list(gone), estimate());
        }

    }

}
