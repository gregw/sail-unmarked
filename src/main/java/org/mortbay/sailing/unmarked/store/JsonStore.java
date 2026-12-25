package org.mortbay.sailing.unmarked.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.mortbay.sailing.unmarked.model.CourseRecord;
import org.mortbay.sailing.unmarked.model.CourseSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * On-disk JSON persistence for what boats sent and what happened in a race: records,
 * archived course geometry, and race conduct. No database: files a person can read, copy
 * and back up.
 *
 * <p>Layout under {@code <root>/store/}:
 * <pre>
 *   records/{club}/{course}/{date}/{boatId}-{HHmmss±hhmm}.json — one boat's run at a course
 *   courses/{revision}.json                    — a snapshot's geometry, kept for good
 *   conduct/{club}/{series}/{race}.json        — what happened in one race
 *   journal/{yyyy-MM}.jsonl                    — append-only, every accepted write
 * </pre>
 * The per-club {@code ledger/} beside these belongs to {@link CourseLedger}.
 *
 * <p>One file per run, because the writers are independent: forty phones post whenever
 * their own signal comes back, and a shared file would make every one of those a
 * read-modify-write of a document the others are also writing. Filed by course and day
 * with <b>no race in the path</b>, because a record is a run at a course and a race is
 * something that sometimes happens on one; the race is a field on the record, and the
 * results pages filter on it.
 *
 * <p><b>Course geometry is archived by revision when a snapshot is taken</b>, and never
 * rewritten or deleted. There is no value in keeping every geometry the editor produced —
 * most was typed over a second later — but anything captured may be published, and a
 * design somebody sailed has to survive being edited afterwards, or its records become
 * uninterpretable.
 *
 * <p>Three properties are not optional for a store of evidence, and one more that is
 * particular to this application:
 * <ul>
 *   <li><b>Atomic writes.</b> Written to a sibling {@code .tmp} and moved into place, so a
 *       crash or a full disk can never leave a half-written record where a good one was.</li>
 *   <li><b>A journal.</b> Every accepted post also appends one self-describing line, which
 *       is the recovery path for what atomic writes cannot cover.</li>
 *   <li><b>Defensive loading.</b> A corrupt file is reported through {@link #loadErrors()}
 *       and skipped, never allowed to stop the server starting.</li>
 *   <li><b>Records are never edited.</b> A boat's record is evidence, not a document. A
 *       resubmission supersedes rather than mutates — see {@link #save}.</li>
 * </ul>
 */
public class JsonStore
{
    private static final Logger LOG = LoggerFactory.getLogger(JsonStore.class);

    private static final JsonMapper MAPPER = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .enable(SerializationFeature.INDENT_OUTPUT)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build();

    /** Journal lines are one per line, so they must not be pretty-printed. */
    private static final JsonMapper JOURNAL_MAPPER = JsonMapper.builder()
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build();

    private static final DateTimeFormatter JOURNAL_MONTH =
        DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC);

    /**
     * The start time in a record's filename, with its offset, so two runs in a day do not
     * collide and so the name says which day's clock it is on.
     *
     * <p>{@code Z} here is the OFFSET pattern letter, which writes {@code +1000} — and
     * {@code +0000} rather than a bare {@code Z} for zero, so every name is the same width.
     */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("HHmmssZ");

    private final Path recordsDir;
    private final Path coursesDir;
    private final Path journalDir;
    private final Path conductDir;
    private final List<String> loadErrors = new ArrayList<>();

    public JsonStore(Path dataRoot)
    {
        Path storeDir = dataRoot.resolve("store");
        this.recordsDir = storeDir.resolve("records");
        this.coursesDir = storeDir.resolve("courses");
        this.journalDir = storeDir.resolve("journal");
        this.conductDir = storeDir.resolve("conduct");
    }

    public void start() throws IOException
    {
        Files.createDirectories(recordsDir);
        Files.createDirectories(coursesDir);
        Files.createDirectories(journalDir);
        Files.createDirectories(conductDir);
        LOG.info("Store at {}", recordsDir.toAbsolutePath());
    }

    /**
     * Store a boat's record, filed under the race day in the CLUB's own timezone, superseding
     * any earlier one for the same boat and start time.
     *
     * <p>Superseding rather than merging is the deliberate part. The ordinary reason for a
     * second post is the same record arriving again with its fixes attached, and the boat
     * is the authority on its own race — the server has no basis on which to prefer half
     * of one version and half of another. The journal keeps what was replaced, so a
     * resubmission that quietly dropped a crossing is still visible afterwards.
     *
     * <p><b>The zone is required, and there is deliberately no overload that omits it.</b> A
     * convenience that lets a caller skip the one fact the file layout depends on is a
     * convenience that will eventually file somebody's race on the wrong day.
     *
     * @param zone the club's zone, from its programme file. Null is still possible — a record
     *             for a series retired between the sailing and the submitting — and falls back
     *             to UTC, loudly. See {@link #recordFile}.
     */
    public void save(CourseRecord record, ZoneId zone) throws IOException
    {
        Path file = recordFile(record, zone);
        Files.createDirectories(file.getParent());
        writeAtomic(file, MAPPER.writeValueAsBytes(record));
        journal("record", record);
    }

    /**
     * Archive a course design under its revision, if it is not already there.
     *
     * <p>Written once and never rewritten: a revision names one geometry, so a second
     * snapshot with the same revision is the same course and re-writing it would only risk
     * replacing a good file with a worse one.
     */
    public void archive(CourseSnapshot snapshot) throws IOException
    {
        Path file = coursesDir.resolve(safe(snapshot.revision()) + ".json");
        if (Files.exists(file))
            return;
        Files.createDirectories(coursesDir);
        writeAtomic(file, MAPPER.writeValueAsBytes(snapshot));
        journal("course", snapshot);
    }

    /** The archived design a record names, so a track can still be read months later. */
    public Optional<CourseSnapshot> course(String revision)
    {
        Path file = coursesDir.resolve(safe(revision) + ".json");
        if (!Files.isRegularFile(file))
            return Optional.empty();
        try
        {
            return Optional.of(MAPPER.readValue(Files.readAllBytes(file), CourseSnapshot.class));
        }
        catch (IOException e)
        {
            loadErrors.add(file + ": " + e.getMessage());
            // THE MESSAGE, NOT THE TRACE. A corrupt file is an expected condition here — the
            // whole point of loading defensively — and a Jackson stack trace tells nobody
            // anything they can act on: the line and column are in the message, and that is
            // what says where to look. A passing build that prints stack traces teaches
            // people to scroll past stack traces. The trace is kept at debug for the case
            // where it is not the file that is wrong.
            LOG.error("Could not read course {}: {}", file, e.toString());
            LOG.debug("Could not read course {}", file, e);
            return Optional.empty();
        }
    }

    /** Every run at a course on one day, skipping any file that will not read. */
    public List<CourseRecord> day(String club, String course, LocalDate date)
    {
        return readAll(recordsDir.resolve(safe(club)).resolve(safe(course)).resolve(date.toString()));
    }

    /**
     * Every ranked run at one course geometry, quickest first.
     *
     * <p>Only {@link org.mortbay.sailing.unmarked.model.JoinMode#RECORD} runs, and only
     * against the SAME revision: a course edited between two attempts is two courses, and
     * ranking across the edit would be comparing different water.
     */
    public List<CourseRecord> best(String club, String course, String revision)
    {
        Path dir = recordsDir.resolve(safe(club)).resolve(safe(course));
        if (!Files.isDirectory(dir))
            return List.of();
        List<CourseRecord> ranked = new ArrayList<>();
        try (Stream<Path> days = Files.list(dir))
        {
            days.filter(Files::isDirectory).sorted().forEach(day -> readAll(day).stream()
                .filter(CourseRecord::ranked)
                .filter(r -> revision == null || revision.equals(r.courseRevision()))
                .forEach(ranked::add));
        }
        catch (IOException e)
        {
            loadErrors.add(dir + ": " + e.getMessage());
        }
        ranked.sort(Comparator.comparingLong(r -> r.elapsedSeconds().orElse(Long.MAX_VALUE)));
        return ranked;
    }

    private List<CourseRecord> readAll(Path dir)
    {
        if (!Files.isDirectory(dir))
            return List.of();
        List<CourseRecord> records = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir))
        {
            files.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().forEach(f ->
            {
                try
                {
                    records.add(MAPPER.readValue(Files.readAllBytes(f), CourseRecord.class));
                }
                catch (IOException e)
                {
                    // Skipped and reported. One boat's bad file must not empty the results
                    // for everyone who sailed that evening.
                    loadErrors.add(f + ": " + e.getMessage());
                    LOG.error("Could not read record {}: {}", f, e.toString());
                    LOG.debug("Could not read record {}", f, e);
                }
            });
        }
        catch (IOException e)
        {
            loadErrors.add(dir + ": " + e.getMessage());
        }
        return records;
    }

    /**
     * Where a run is filed: the club's race DAY, and the instant with its offset.
     *
     * <p>The start time is in the NAME rather than only in the file, so a boat may sail the
     * same course twice in a day and so a resubmission of the same run — the ordinary case,
     * when the full track arrives later over wifi — lands on the same file and supersedes it
     * rather than accumulating.
     *
     * <p><b>A RACE DAY IS THE CLUB'S LOCAL DAY</b>, the same day everything else in this system
     * means: {@code raceId} names a variant for the local day, {@code Race.on()} compares against
     * {@code LocalDate.now(programme timezone)}, and the chain from one race to the next fires
     * only within one local day. A UTC day would part company with all of those at the edges —
     * a Thursday evening race in New York (20:00 EDT) would file under Friday, and any Sydney
     * morning before 10:00 under yesterday.
     *
     * <p><b>The CLUB's zone rather than the boat's</b>, which is the part worth being deliberate
     * about. A race day belongs to the club running it, so a visitor whose phone is on another
     * zone — or set wrong — still files under the day everybody else sailed. Taking it from the
     * boat would let one race day land in two directories.
     *
     * <p><b>And the FILENAME carries the offset</b> ({@code 002312+1000}), so the file says what
     * it means without its directory. The offset does not go on the date segment: that would be
     * neither an instant nor a day, and two offsets for one day would be two directories. The
     * offset belongs on the instant, which is the only thing that has one.
     *
     * <p>Zero offset writes {@code +0000} rather than {@code Z}, so every name in every club's
     * store is the same shape and the same width.
     */
    private Path recordFile(CourseRecord record, ZoneId zone)
    {
        Instant at = record.startTime() != null ? record.startTime() : Instant.now();
        // UTC only when the caller could not say. Logged, because a record filed on the wrong
        // day is not something anybody notices until they go looking for it.
        ZoneId where = zone;
        if (where == null)
        {
            where = ZoneOffset.UTC;
            LOG.warn("No club timezone for {}/{} — filing {} by UTC day, which is right only "
                + "for a club on UTC", record.club(), record.series(), record.boatId());
        }
        ZonedDateTime local = at.atZone(where);
        return recordsDir.resolve(safe(record.club()))
            .resolve(safe(record.course()))
            .resolve(local.toLocalDate().toString())
            .resolve(safe(record.boatId()) + "-" + STAMP.format(local) + ".json");
    }

    /**
     * What happened in one race: who joined, what was said, which flags were raised.
     *
     * <p><b>Here rather than in the series YAML, and the line matters</b> (dialog §12.5). A race's DEFINITION is configuration — a date, a format, a course per division —
     * and belongs in the file a club diffs and could hand to another club. Its CONDUCT is a
     * record of an afternoon involving real people, which is what this directory is for and why
     * it is gitignored. Keeping the line is what stops a programme file filling up with a
     * Saturday.
     *
     * <p>Written whole on every change rather than appended to. A race's conduct is kilobytes —
     * a channel is as long as a race — and a document rewritten atomically cannot be caught
     * half-way, where an append that failed mid-line leaves a file nothing can read.
     */
    public void saveConduct(String club, String series, String race, Object document)
        throws IOException
    {
        Path file = conductFile(club, series, race);
        Files.createDirectories(file.getParent());
        writeAtomic(file, MAPPER.writeValueAsBytes(document));
    }

    /** One race's conduct, or empty — which is the ordinary case for a race nobody has run. */
    public Optional<Map<String, Object>> conduct(String club, String series, String race)
    {
        Path file = conductFile(club, series, race);
        if (!Files.isRegularFile(file))
            return Optional.empty();
        try
        {
            @SuppressWarnings("unchecked")
            Map<String, Object> read = MAPPER.readValue(Files.readAllBytes(file), Map.class);
            return Optional.ofNullable(read);
        }
        catch (Exception e)
        {
            // Defensive, like every other load here: one unreadable race must not take the
            // afternoon's other races down with it.
            loadErrors.add(file + ": " + e.getMessage());
            LOG.error("Could not read conduct {}: {}", file, e.toString());
            LOG.debug("Could not read conduct {}", file, e);
            return Optional.empty();
        }
    }

    /**
     * Follow a series rename: its races' conduct is found by the series, so what is left under
     * the old name is a channel nobody can open again.
     *
     * <p>Conduct already under the new name belonged to an earlier series that was called that,
     * and is set aside beside the race rather than overwritten: it is a record of real people's
     * racing, and it is not this series'.
     */
    public void renameConduct(String club, String from, String to) throws IOException
    {
        Path source = conductDir.resolve(safe(club)).resolve(safe(from));
        if (!Files.isDirectory(source))
            return;
        Files.createDirectories(conductDir.resolve(safe(club)).resolve(safe(to)));
        List<Path> held;
        try (Stream<Path> files = Files.list(source))
        {
            held = files.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().toList();
        }
        for (Path file : held)
        {
            String race = file.getFileName().toString().replaceFirst("\\.json$", "");
            Path target = conductFile(club, to, race);
            if (Files.exists(target))
            {
                Path aside = target.resolveSibling(race + ".json.displaced-" + Instant.now().toEpochMilli());
                Files.move(target, aside);
                LOG.warn("Conduct already at {} was set aside as {}", target, aside.getFileName());
            }
            Optional<Map<String, Object>> document = conduct(club, from, race);
            if (document.isEmpty())
            {
                // Unreadable, and reported by the read. It still goes where its series went.
                Files.move(file, target);
                continue;
            }
            document.get().put("series", to);
            // Written before the old one goes, so a crash between leaves two copies, never none.
            saveConduct(club, to, race, document.get());
            Files.delete(file);
        }
        try (Stream<Path> left = Files.list(source))
        {
            if (left.findAny().isPresent())
                return;
        }
        Files.delete(source);
    }

    private Path conductFile(String club, String series, String race)
    {
        return conductDir.resolve(safe(club)).resolve(safe(series)).resolve(safe(race) + ".json");
    }

    public List<String> loadErrors()
    {
        return Collections.unmodifiableList(loadErrors);
    }

    /**
     * Path segments come off the wire, so they are constrained rather than trusted. A boat
     * id of {@code ../../../etc} would otherwise be a request to write outside the store.
     */
    static String safe(String segment)
    {
        if (segment == null || segment.isBlank())
            throw new IllegalArgumentException("empty path segment");
        String cleaned = segment.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        // A dot has to stay legal — club ids are domains, "myc.org.au" — so neutralising
        // the separators is not enough on its own: ".." has to go too, wherever it falls.
        if (cleaned.startsWith(".") || cleaned.contains(".."))
            throw new IllegalArgumentException("unusable path segment: " + segment);
        return cleaned;
    }

    private void writeAtomic(Path file, byte[] bytes) throws IOException
    {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        try
        {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        }
        catch (java.nio.file.AtomicMoveNotSupportedException e)
        {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void journal(String what, Object value)
    {
        Path file = journalDir.resolve(JOURNAL_MONTH.format(Instant.now()) + ".jsonl");
        try
        {
            String line = JOURNAL_MAPPER.writeValueAsString(
                Map.of("at", Instant.now().toString(), "what", what, "value", value));
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        catch (IOException e)
        {
            // The record itself is already safely on disk. Losing a journal line is worth
            // a loud log and nothing more; failing the boat's post because the journal is
            // full would throw away the thing we actually wanted to keep.
            LOG.error("Could not journal {}", what, e);
        }
    }
}
