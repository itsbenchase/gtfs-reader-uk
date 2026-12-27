import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class GtfsGbSplitter {

    // Replace with the folder containing all your TNDS GTFS ZIPs
    private static final String ZIP_FOLDER = "zips";

    private static final DateTimeFormatter GTFS_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private enum GbNation {
        GREAT_BRITAIN,   // England, Wales, Scotland (TNDS scope)
        ENGLAND_WALES,
        SCOTLAND
    }

    private static final GbNation ACTIVE_NATION = GbNation.GREAT_BRITAIN;
    private static final int HOLIDAY_WINDOW_DAYS = 90;

    public static void main(String[] args) throws Exception {
        Path folder = Path.of(ZIP_FOLDER);
        if (!Files.isDirectory(folder)) {
            System.err.println("Folder not found: " + folder.toAbsolutePath());
            return;
        }

        List<Path> zipPaths;
        try (var stream = Files.list(folder)) {
            zipPaths = stream
                    .filter(f -> Files.isRegularFile(f) && f.toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                    .sorted()
                    .toList();
        }
        if (zipPaths.isEmpty()) {
            System.err.println("No .zip files found in: " + folder.toAbsolutePath());
            return;
        }

        LocalDate today = LocalDate.now();
        int windowStart = Integer.parseInt(today.format(GTFS_DATE));
        int windowEnd = Integer.parseInt(today.plusDays(7).format(GTFS_DATE));
        Set<LocalDate> gbHolidays90d = ukBankHolidaysInWindow(today, HOLIDAY_WINDOW_DAYS, ACTIVE_NATION);

        Path stagingRoot = Path.of("staging");
        Files.createDirectories(stagingRoot);
        Files.createDirectories(Path.of("agencies"));
        Files.createDirectories(Path.of("trips"));
        Files.createDirectories(Path.of("routes"));
        Files.createDirectories(Path.of("stops"));

        Set<String> agencySlugs = new LinkedHashSet<>();
        Map<String, AgencyRegistryEntry> masterAgencies = new LinkedHashMap<>();
        Path globalStopsPath = stagingRoot.resolve("stops.tsv");
        Set<String> seenGlobalStops = new HashSet<>();

        // Pass 1 & 2: per-ZIP metadata + streamed stop_times partitioning to disk
        try (BufferedWriter stopsOut = Files.newBufferedWriter(globalStopsPath, StandardCharsets.UTF_8)) {
            for (int zipOrder = 0; zipOrder < zipPaths.size(); zipOrder++) {
                Path zipPath = zipPaths.get(zipOrder);
                System.out.println("Staging ZIP [" + zipOrder + "]: " + zipPath);
                stageZip(zipPath, zipOrder, windowStart, windowEnd, gbHolidays90d,
                        stagingRoot, agencySlugs, masterAgencies, stopsOut, seenGlobalStops);
            }
        }

        // Pass 3: deduplicate & materialize final files one agency at a time
        for (String slug : agencySlugs) {
            System.out.println("Writing agency: " + slug);
            finalizeAgency(slug, stagingRoot, globalStopsPath);
        }

        writeMasterAgencyList(masterAgencies);
        System.out.println("Done. Agencies written: " + agencySlugs.size());
    }

    private static void stageZip(
            Path zipPath,
            int zipOrder,
            int windowStart,
            int windowEnd,
            Set<LocalDate> gbHolidays90d,
            Path stagingRoot,
            Set<String> agencySlugs,
            Map<String, AgencyRegistryEntry> masterAgencies,
            BufferedWriter stopsOut,
            Set<String> seenGlobalStops
    ) throws IOException {
        Map<String, ZipEntry> entries = new HashMap<>();
        try (ZipFile zf = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.isDirectory()) {
                    String base = Path.of(e.getName()).getFileName().toString().toLowerCase(Locale.ROOT);
                    entries.put(base, e);
                }
            }

            Map<String, String> agencyNames = new LinkedHashMap<>();
            if (entries.containsKey("agency.txt")) {
                readCsv(zf, entries.get("agency.txt"), (h, row) -> {
                    String id = col(row, h, "agency_id");
                    String name = col(row, h, "agency_name");
                    String key = id.isEmpty() ? (name.isEmpty() ? "default_agency" : name) : id;
                    agencyNames.put(key, name.isEmpty() ? key : name);
                    recordMasterAgency(masterAgencies, id, name, zipOrder);
                });
            }
            String fallbackAgencyId = agencyNames.isEmpty() ? "default_agency" : agencyNames.keySet().iterator().next();
            if (agencyNames.isEmpty()) {
                recordMasterAgency(masterAgencies, fallbackAgencyId, fallbackAgencyId, zipOrder);
            }

            if (entries.containsKey("stops.txt")) {
                readCsv(zf, entries.get("stops.txt"), (h, row) -> {
                    String type = col(row, h, "location_type");
                    if ("2".equals(type) || "3".equals(type)) return;
                    String id = col(row, h, "stop_id");
                    if (!id.isEmpty() && seenGlobalStops.add(id)) {
                        try {
                            stopsOut.write(id + "\t" + cleanTab(col(row, h, "stop_name")) + "\t"
                                    + col(row, h, "stop_lat") + "\t" + col(row, h, "stop_lon"));
                            stopsOut.newLine();
                        } catch (IOException ex) {
                            throw new UncheckedIOException(ex);
                        }
                    }
                });
            }

            Map<String, ServiceProfile> zipServices = new HashMap<>();
            if (entries.containsKey("calendar.txt")) {
                readCsv(zf, entries.get("calendar.txt"), (h, row) -> {
                    int start = parseIntSafe(col(row, h, "start_date"), Integer.MAX_VALUE);
                    int end = parseIntSafe(col(row, h, "end_date"), Integer.MIN_VALUE);
                    if (end >= windowStart && start <= windowEnd) {
                        String sid = col(row, h, "service_id");
                        ServiceProfile p = zipServices.computeIfAbsent(sid, k -> new ServiceProfile());
                        p.activeDays[0] = "1".equals(col(row, h, "monday"));
                        p.activeDays[1] = "1".equals(col(row, h, "tuesday"));
                        p.activeDays[2] = "1".equals(col(row, h, "wednesday"));
                        p.activeDays[3] = "1".equals(col(row, h, "thursday"));
                        p.activeDays[4] = "1".equals(col(row, h, "friday"));
                        p.activeDays[5] = "1".equals(col(row, h, "saturday"));
                        p.activeDays[6] = "1".equals(col(row, h, "sunday"));
                        p.activeInWindow = true;
                    }
                });
            }

            if (entries.containsKey("calendar_dates.txt")) {
                readCsv(zf, entries.get("calendar_dates.txt"), (h, row) -> {
                    String rawDate = col(row, h, "date");
                    int dateVal = parseIntSafe(rawDate, -1);
                    if (dateVal < windowStart || dateVal > windowEnd) return;
                    LocalDate d = LocalDate.parse(rawDate, GTFS_DATE);
                    if (gbHolidays90d.contains(d)) return;

                    String sid = col(row, h, "service_id");
                    int type = parseIntSafe(col(row, h, "exception_type"), 0);
                    ServiceProfile p = zipServices.computeIfAbsent(sid, k -> new ServiceProfile());
                    p.activeInWindow = true;
                    int dow = d.getDayOfWeek().getValue() - 1;
                    if (type == 1) p.activeDays[dow] = true;
                    else if (type == 2) p.activeDays[dow] = false;
                });
            }

            Map<String, RouteInfo> zipRoutes = new HashMap<>();
            Map<String, BufferedWriter> routeWriters = new HashMap<>();
            Map<String, BufferedWriter> tripWriters = new HashMap<>();
            Map<String, BufferedWriter> stopTimeWriters = new HashMap<>();
            Map<String, Long> skippedZeroDayTrips = new HashMap<>();

            try {
                if (entries.containsKey("routes.txt")) {
                    readCsv(zf, entries.get("routes.txt"), (h, row) -> {
                        String routeId = col(row, h, "route_id");
                        String agencyId = col(row, h, "agency_id");
                        if (agencyId.isEmpty()) agencyId = fallbackAgencyId;
                        String slug = sanitizeFileSlug(agencyId);
                        agencySlugs.add(slug);

                        String shortName = col(row, h, "route_short_name");
                        String longName = col(row, h, "route_long_name");
                        String displayName = shortName.isEmpty() ? routeId : shortName;
                        String scopedRouteKey = zipOrder + "#" + routeId;
                        zipRoutes.put(routeId, new RouteInfo(scopedRouteKey, slug, displayName, longName));

                        try {
                            BufferedWriter rw = getWriter(routeWriters, stagingRoot.resolve(slug).resolve("routes.tsv"));
                            rw.write(scopedRouteKey + "\t" + cleanTab(displayName) + "\t" + cleanTab(longName));
                            rw.newLine();
                        } catch (IOException ex) {
                            throw new UncheckedIOException(ex);
                        }
                    });
                }

                // Scoped tripId -> TripRef (dropped at end of ZIP)
                Map<String, TripRef> tripToRef = new HashMap<>();
                Map<String, Set<String>> slugToServices = new HashMap<>();

                if (entries.containsKey("trips.txt")) {
                    readCsv(zf, entries.get("trips.txt"), (h, row) -> {
                        String sid = col(row, h, "service_id");
                        ServiceProfile sp = zipServices.get(sid);

                        String routeId = col(row, h, "route_id");
                        RouteInfo ri = zipRoutes.get(routeId);
                        String slug = (ri != null) ? ri.agencySlug : sanitizeFileSlug(fallbackAgencyId);

                        if (sp == null || !sp.activeInWindow || !sp.hasAnyOperatingDay()) {
                            skippedZeroDayTrips.merge(slug, 1L, Long::sum);
                            return;
                        }

                        String scopedRouteKey = (ri != null) ? ri.routeId : (zipOrder + "#" + routeId);
                        String scopedServiceKey = zipOrder + "#" + sid;
                        agencySlugs.add(slug);

                        String tripId = col(row, h, "trip_id");
                        String scopedTripId = zipOrder + "#" + tripId;
                        String headsign = col(row, h, "trip_headsign");
                        if (headsign.isEmpty()) headsign = "no headsign";
                        String routeLabel = (ri != null) ? ri.displayName : routeId;

                        tripToRef.put(tripId, new TripRef(slug, scopedTripId, zipOrder));
                        slugToServices.computeIfAbsent(slug, k -> new HashSet<>()).add(sid);

                        try {
                            BufferedWriter tw = getWriter(tripWriters, stagingRoot.resolve(slug).resolve("trips.tsv"));
                            tw.write(scopedTripId + "\t" + zipOrder + "\t" + cleanTab(tripId)
                                    + "\t" + cleanTab(scopedRouteKey) + "\t" + cleanTab(routeLabel)
                                    + "\t" + cleanTab(scopedServiceKey) + "\t" + cleanTab(headsign));
                            tw.newLine();
                        } catch (IOException ex) {
                            throw new UncheckedIOException(ex);
                        }
                    });
                }

                for (var entry : skippedZeroDayTrips.entrySet()) {
                    Path skipFile = stagingRoot.resolve(entry.getKey()).resolve("skipped_zero_day_trips.txt");
                    Files.createDirectories(skipFile.getParent());
                    try (BufferedWriter sw = new BufferedWriter(
                            new OutputStreamWriter(new FileOutputStream(skipFile.toFile(), true), StandardCharsets.UTF_8))) {
                        sw.write("zip[" + zipOrder + "]=" + entry.getValue());
                        sw.newLine();
                    }
                }

                for (var entry : slugToServices.entrySet()) {
                    Path svcFile = stagingRoot.resolve(entry.getKey()).resolve("services.tsv");
                    Files.createDirectories(svcFile.getParent());
                    try (BufferedWriter sw = new BufferedWriter(
                            new OutputStreamWriter(new FileOutputStream(svcFile.toFile(), true), StandardCharsets.UTF_8), 1 << 16)) {
                        for (String sid : entry.getValue()) {
                            ServiceProfile sp = zipServices.get(sid);
                            if (sp == null || !sp.hasAnyOperatingDay()) continue;
                            StringBuilder mask = new StringBuilder(7);
                            for (int i = 0; i < 7; i++) mask.append(sp.activeDays[i] ? '1' : '0');
                            sw.write(zipOrder + "#" + sid + "\t" + mask);
                            sw.newLine();
                        }
                    }
                }

                if (entries.containsKey("stop_times.txt") && !tripToRef.isEmpty()) {
                    streamStopTimesToStaging(zf, entries.get("stop_times.txt"), tripToRef, stagingRoot, stopTimeWriters);
                }
            } finally {
                closeAll(routeWriters.values());
                closeAll(tripWriters.values());
                closeAll(stopTimeWriters.values());
            }
        }
    }

    private static void recordMasterAgency(
            Map<String, AgencyRegistryEntry> masterAgencies,
            String rawAgencyId,
            String rawAgencyName,
            int zipOrder
    ) {
        String id = rawAgencyId.isEmpty() ? rawAgencyName : rawAgencyId;
        if (id.isEmpty()) id = "default_agency";
        String slug = sanitizeFileSlug(id);

        AgencyRegistryEntry entry = masterAgencies.computeIfAbsent(slug, AgencyRegistryEntry::new);
        if (!rawAgencyId.isEmpty()) entry.rawIds.add(rawAgencyId);
        if (!rawAgencyName.isEmpty()) entry.names.add(rawAgencyName);
        entry.zipOrders.add(zipOrder);
    }

    private static void writeMasterAgencyList(Map<String, AgencyRegistryEntry> masterAgencies) throws IOException {
        Path csvOut = Path.of("agencies", "agency_master.csv");
        List<AgencyRegistryEntry> sorted = new ArrayList<>(masterAgencies.values());
        sorted.sort(Comparator.comparing(e -> e.slug));

        try (BufferedWriter bw = Files.newBufferedWriter(csvOut, StandardCharsets.UTF_8)) {
            bw.write("slug,agency_ids,agency_names,zip_orders,name_conflict");
            bw.newLine();
            for (AgencyRegistryEntry e : sorted) {
                boolean conflict = e.names.size() > 1;
                String zips = e.zipOrders.stream().map(String::valueOf).reduce((a, b) -> a + ";" + b).orElse("");
                bw.write(
                        csvEscape(e.slug) + "," +
                        csvEscape(String.join(" | ", e.rawIds)) + "," +
                        csvEscape(String.join(" | ", e.names)) + "," +
                        csvEscape(zips) + "," +
                        conflict
                );
                bw.newLine();
            }
        }
    }

    private static String csvEscape(String s) {
        String cleaned = s.replace("\r", " ").replace("\n", " ");
        if (cleaned.indexOf(',') >= 0 || cleaned.indexOf('"') >= 0) {
            return "\"" + cleaned.replace("\"", "\"\"") + "\"";
        }
        return cleaned;
    }

    private static void streamStopTimesToStaging(
            ZipFile zf,
            ZipEntry entry,
            Map<String, TripRef> tripToRef,
            Path stagingRoot,
            Map<String, BufferedWriter> writers
    ) throws IOException {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(zf.getInputStream(entry), StandardCharsets.UTF_8), 1 << 18)) {
            String headerLine = br.readLine();
            if (headerLine == null) return;
            List<String> headers = parseCsvLine(headerLine.replace("\uFEFF", ""));
            int tripIdx = headers.indexOf("trip_id");
            int depIdx = headers.indexOf("departure_time");
            int stopIdx = headers.indexOf("stop_id");
            int seqIdx = headers.indexOf("stop_sequence");
            if (tripIdx < 0 || depIdx < 0 || stopIdx < 0) return;

            String line;
            long count = 0;
            while ((line = br.readLine()) != null) {
                if (++count % 5_000_000 == 0) {
                    System.out.println("  stop_times rows streamed: " + count);
                }
                List<String> row = parseCsvLine(line);
                if (tripIdx >= row.size()) continue;
                TripRef ref = tripToRef.get(row.get(tripIdx));
                if (ref == null) continue;

                String depRaw = depIdx < row.size() ? row.get(depIdx) : "";
                if (depRaw.length() < 5) continue;
                String formattedTime = formatDeparture(depRaw);
                String stopId = stopIdx < row.size() ? row.get(stopIdx) : "";
                String seq = (seqIdx >= 0 && seqIdx < row.size()) ? row.get(seqIdx) : "0";

                BufferedWriter w = getWriter(writers, stagingRoot.resolve(ref.slug).resolve("stop_times.tsv"));
                w.write(ref.scopedTripId + "\t" + seq + "\t" + formattedTime + "\t" + stopId);
                w.newLine();
            }
        }
    }

    private static void finalizeAgency(String slug, Path stagingRoot, Path globalStopsPath) throws IOException {
        Path agencyDir = stagingRoot.resolve(slug);

        Map<String, List<Integer>> serviceDays = new HashMap<>();
        Path svcPath = agencyDir.resolve("services.tsv");
        if (Files.exists(svcPath)) {
            try (BufferedReader br = Files.newBufferedReader(svcPath, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length < 2 || serviceDays.containsKey(p[0])) continue;
                    List<Integer> days = new ArrayList<>();
                    for (int i = 0; i < Math.min(7, p[1].length()); i++) {
                        if (p[1].charAt(i) == '1') days.add(i);
                    }
                    if (!days.isEmpty()) serviceDays.put(p[0], days);
                }
            }
        }

        Map<String, RouteInfo> routes = new LinkedHashMap<>();
        Path routesPath = agencyDir.resolve("routes.tsv");
        if (Files.exists(routesPath)) {
            try (BufferedReader br = Files.newBufferedReader(routesPath, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length >= 3) {
                        routes.putIfAbsent(p[0], new RouteInfo(p[0], slug, p[1], p[2]));
                    }
                }
            }
        }

        Map<String, TripRecord> tripsByScopedId = new LinkedHashMap<>();
        Path tripsPath = agencyDir.resolve("trips.tsv");
        if (Files.exists(tripsPath)) {
            try (BufferedReader br = Files.newBufferedReader(tripsPath, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length >= 7) {
                        if (!serviceDays.containsKey(p[5])) continue;
                        int zipOrder = parseIntSafe(p[1], 0);
                        tripsByScopedId.putIfAbsent(p[0],
                                new TripRecord(p[0], zipOrder, p[2], p[3], p[4], p[5], p[6]));
                    }
                }
            }
        }

        Path stPath = agencyDir.resolve("stop_times.tsv");
        if (Files.exists(stPath)) {
            try (BufferedReader br = Files.newBufferedReader(stPath, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length < 4) continue;
                    TripRecord tr = tripsByScopedId.get(p[0]);
                    if (tr != null) {
                        int seq = parseIntSafe(p[1], Integer.MAX_VALUE);
                        String sig = seq + "|" + p[2] + "|" + p[3];
                        if (tr.seenStopSignatures.add(sig)) {
                            tr.stopTimes.add(new StopTimeEntry(seq, p[2], p[3]));
                        }
                    }
                }
            }
        }

        for (TripRecord tr : tripsByScopedId.values()) {
            tr.stopTimes.sort(Comparator
                    .comparingInt((StopTimeEntry s) -> s.seq)
                    .thenComparing(s -> s.departure));
        }

        long exactRunDrops = 0;
        long exactDrops = 0;
        long semanticMerges = 0;

        // 1. Strict exact-run dedup across border ZIPs (days + ordered stopId@departure, ignoring routeLabel/headsign)
        Map<String, TripRecord> byExactRun = new HashMap<>();
        List<TripRecord> afterExactRun = new ArrayList<>();
        for (TripRecord tr : tripsByScopedId.values()) {
            List<Integer> days = serviceDays.getOrDefault(tr.serviceId, List.of());
            if (days.isEmpty()) continue;
            String exactRunKey = buildExactRunKey(tr, days);

            TripRecord prevRun = byExactRun.get(exactRunKey);
            if (prevRun != null) {
                exactRunDrops++;
                if (isBetterTrip(tr, prevRun)) {
                    byExactRun.put(exactRunKey, tr);
                }
            } else {
                byExactRun.put(exactRunKey, tr);
            }
        }

        // Preserve deterministic order for surviving exact-run winners
        Set<String> winningScopedIds = new HashSet<>();
        for (TripRecord tr : byExactRun.values()) {
            winningScopedIds.add(tr.scopedTripId);
        }
        for (TripRecord tr : tripsByScopedId.values()) {
            if (winningScopedIds.contains(tr.scopedTripId)) {
                afterExactRun.add(tr);
            }
        }

        // 2. Raw trip_id overlap + semantic dedup on surviving runs
        Map<String, TripRecord> byRawTripId = new HashMap<>();
        Map<String, TripRecord> bySemanticKey = new HashMap<>();

        for (TripRecord tr : afterExactRun) {
            List<Integer> days = serviceDays.getOrDefault(tr.serviceId, List.of());
            if (days.isEmpty()) continue;
            String semanticKey = buildSemanticKey(tr, days);

            TripRecord prevRaw = byRawTripId.get(tr.rawTripId);
            if (prevRaw != null) {
                exactDrops++;
                if (isBetterTrip(tr, prevRaw)) {
                    byRawTripId.put(tr.rawTripId, tr);
                }
                continue;
            }
            byRawTripId.put(tr.rawTripId, tr);

            TripRecord prevSem = bySemanticKey.get(semanticKey);
            if (prevSem != null) {
                semanticMerges++;
                if (isBetterTrip(tr, prevSem)) {
                    bySemanticKey.put(semanticKey, tr);
                }
            } else {
                bySemanticKey.put(semanticKey, tr);
            }
        }

        Map<String, TripRecord> finalTrips = new LinkedHashMap<>();
        for (TripRecord tr : bySemanticKey.values()) {
            if (byRawTripId.get(tr.rawTripId) == tr) {
                finalTrips.put(tr.scopedTripId, tr);
            }
        }
        for (TripRecord tr : byRawTripId.values()) {
            finalTrips.putIfAbsent(tr.scopedTripId, tr);
        }

        Set<String> usedStopIds = new LinkedHashSet<>();
        Map<String, String> tripFirstDep = new HashMap<>();

        Path tripOut = Path.of("trips", slug + "_trips.txt");
        try (BufferedWriter bw = Files.newBufferedWriter(tripOut, StandardCharsets.UTF_8)) {
            for (TripRecord tr : finalTrips.values()) {
                List<Integer> days = serviceDays.getOrDefault(tr.serviceId, List.of());
                if (days.isEmpty()) continue;

                List<String> stops = new ArrayList<>(tr.stopTimes.size());
                List<String> times = new ArrayList<>(tr.stopTimes.size());
                for (StopTimeEntry st : tr.stopTimes) {
                    stops.add(st.stopId);
                    times.add(st.departure);
                    usedStopIds.add(st.stopId);
                }
                if (!times.isEmpty()) tripFirstDep.putIfAbsent(tr.scopedTripId, times.get(0));

                bw.write(tr.rawTripId + ";" + tr.routeLabel + ";" + tr.headsign + ";" + days + ";" + stops + ";" + times);
                bw.newLine();
            }
        }

        Path routeOut = Path.of("routes", slug + "_routes.txt");
        try (BufferedWriter bw = Files.newBufferedWriter(routeOut, StandardCharsets.UTF_8)) {
            Map<String, List<TripRecord>> tripsByRoute = new HashMap<>();
            for (TripRecord tr : finalTrips.values()) {
                if (serviceDays.getOrDefault(tr.serviceId, List.of()).isEmpty()) continue;
                tripsByRoute.computeIfAbsent(tr.routeId, k -> new ArrayList<>()).add(tr);
            }
            for (RouteInfo ri : routes.values()) {
                List<TripRecord> rTrips = new ArrayList<>(tripsByRoute.getOrDefault(ri.routeId, List.of()));
                rTrips.sort(Comparator.comparing(t -> tripFirstDep.getOrDefault(t.scopedTripId, "99:99")));
                List<String> ids = new ArrayList<>();
                List<String> depTimes = new ArrayList<>();
                List<List<Integer>> daysList = new ArrayList<>();
                for (TripRecord tr : rTrips) {
                    String dep = tripFirstDep.get(tr.scopedTripId);
                    if (dep == null) continue;
                    ids.add(tr.rawTripId);
                    depTimes.add(dep);
                    daysList.add(serviceDays.getOrDefault(tr.serviceId, List.of()));
                }
                bw.write(ri.displayName + ";" + ri.longName + ";" + ids + ";" + depTimes + ";" + daysList);
                bw.newLine();
            }
        }

        Map<String, String> stopLines = new HashMap<>();
        try (BufferedReader br = Files.newBufferedReader(globalStopsPath, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split("\t", -1);
                if (p.length >= 4 && usedStopIds.contains(p[0])) {
                    stopLines.put(p[0], p[0] + "," + p[1] + "," + p[2] + "," + p[3]);
                }
            }
        }
        Path stopOut = Path.of("stops", slug + "_stops.txt");
        try (BufferedWriter bw = Files.newBufferedWriter(stopOut, StandardCharsets.UTF_8)) {
            for (String stopId : usedStopIds) {
                String line = stopLines.get(stopId);
                if (line != null) {
                    bw.write(line);
                    bw.newLine();
                }
            }
        }

        Path reportOut = agencyDir.resolve("dedup_report.txt");
        try (BufferedWriter bw = Files.newBufferedWriter(reportOut, StandardCharsets.UTF_8)) {
            bw.write("staged_trips=" + tripsByScopedId.size());
            bw.newLine();
            bw.write("exact_run_border_drops=" + exactRunDrops);
            bw.newLine();
            bw.write("exact_raw_trip_id_overlaps=" + exactDrops);
            bw.newLine();
            bw.write("semantic_duplicate_merges=" + semanticMerges);
            bw.newLine();
            bw.write("final_trips=" + finalTrips.size());
            bw.newLine();
        }
    }

    private static boolean isBetterTrip(TripRecord candidate, TripRecord current) {
        if (candidate.zipOrder != current.zipOrder) {
            return candidate.zipOrder > current.zipOrder;
        }
        return candidate.stopTimes.size() > current.stopTimes.size();
    }

    private static String buildExactRunKey(TripRecord tr, List<Integer> days) {
        StringBuilder sb = new StringBuilder();
        sb.append(days).append('|');
        for (StopTimeEntry st : tr.stopTimes) {
            sb.append(st.stopId).append('@').append(st.departure).append(',');
        }
        return sb.toString();
    }

    private static String buildSemanticKey(TripRecord tr, List<Integer> days) {
        StringBuilder sb = new StringBuilder();
        sb.append(tr.routeLabel.trim().toLowerCase(Locale.ROOT)).append('|').append(days).append('|');
        for (StopTimeEntry st : tr.stopTimes) {
            sb.append(st.stopId).append('@').append(st.departure).append(',');
        }
        return sb.toString();
    }

    private static BufferedWriter getWriter(Map<String, BufferedWriter> map, Path file) throws IOException {
        String key = file.toString();
        BufferedWriter w = map.get(key);
        if (w == null) {
            Files.createDirectories(file.getParent());
            w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file.toFile(), true), StandardCharsets.UTF_8), 1 << 16);
            map.put(key, w);
        }
        return w;
    }

    private static void closeAll(Collection<BufferedWriter> writers) {
        for (BufferedWriter w : writers) {
            try { w.close(); } catch (IOException ignored) {}
        }
    }

    private static String cleanTab(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private static Set<LocalDate> ukBankHolidaysInWindow(LocalDate start, int days, GbNation nation) {
        LocalDate end = start.plusDays(days);
        Set<LocalDate> all = new HashSet<>();
        for (int year = start.getYear(); year <= end.getYear(); year++) {
            addGbHolidaysForYear(all, year, nation);
        }
        Set<LocalDate> inWindow = new HashSet<>();
        for (LocalDate d : all) {
            if (!d.isBefore(start) && !d.isAfter(end)) inWindow.add(d);
        }
        return inWindow;
    }

    private static void addGbHolidaysForYear(Set<LocalDate> out, int year, GbNation nation) {
        boolean ew = nation == GbNation.GREAT_BRITAIN || nation == GbNation.ENGLAND_WALES;
        boolean sc = nation == GbNation.GREAT_BRITAIN || nation == GbNation.SCOTLAND;
        out.add(substituteIfWeekend(LocalDate.of(year, 1, 1)));
        if (sc) {
            LocalDate jan2 = LocalDate.of(year, 1, 2);
            out.add((jan2.getDayOfWeek() == DayOfWeek.SATURDAY || jan2.getDayOfWeek() == DayOfWeek.SUNDAY)
                    ? jan2.plusDays(2) : jan2);
        }
        LocalDate easter = easterSundayAnonymous(year);
        out.add(easter.minusDays(2));
        if (ew) out.add(easter.plusDays(1));
        out.add(firstMonday(year, 5));
        out.add(lastMonday(year, 5));
        if (sc) out.add(firstMonday(year, 8));
        if (ew) out.add(lastMonday(year, 8));
        if (sc) out.add(substituteIfWeekend(LocalDate.of(year, 11, 30)));
        LocalDate xmas = LocalDate.of(year, 12, 25);
        LocalDate boxing = LocalDate.of(year, 12, 26);
        if (xmas.getDayOfWeek() == DayOfWeek.SATURDAY) {
            out.add(xmas.plusDays(2));
            out.add(boxing.plusDays(2));
        } else if (xmas.getDayOfWeek() == DayOfWeek.SUNDAY) {
            out.add(xmas.plusDays(1));
            out.add(boxing.plusDays(2));
        } else {
            out.add(xmas);
            out.add(substituteIfWeekend(boxing));
        }
    }

    private static LocalDate substituteIfWeekend(LocalDate date) {
        return switch (date.getDayOfWeek()) {
            case SATURDAY -> date.plusDays(2);
            case SUNDAY -> date.plusDays(1);
            default -> date;
        };
    }

    private static LocalDate firstMonday(int year, int month) {
        LocalDate d = LocalDate.of(year, month, 1);
        while (d.getDayOfWeek() != DayOfWeek.MONDAY) d = d.plusDays(1);
        return d;
    }

    private static LocalDate lastMonday(int year, int month) {
        LocalDate d = LocalDate.of(year, month, 1).withDayOfMonth(LocalDate.of(year, month, 1).lengthOfMonth());
        while (d.getDayOfWeek() != DayOfWeek.MONDAY) d = d.minusDays(1);
        return d;
    }

    private static LocalDate easterSundayAnonymous(int year) {
        int a = year % 19, b = year / 100, c = year % 100, d = b / 4, e = b % 4;
        int f = (b + 8) / 25, g = (b - f + 1) / 3, h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4, k = c % 4, l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day);
    }

    @FunctionalInterface
    private interface RowConsumer {
        void accept(Map<String, Integer> headerIndex, List<String> row);
    }

    private static void readCsv(ZipFile zf, ZipEntry entry, RowConsumer consumer) throws IOException {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(zf.getInputStream(entry), StandardCharsets.UTF_8), 1 << 16)) {
            String line;
            Map<String, Integer> header = null;
            while ((line = br.readLine()) != null) {
                line = line.replace("\uFEFF", "");
                List<String> row = parseCsvLine(line);
                if (header == null) {
                    header = new HashMap<>();
                    for (int i = 0; i < row.size(); i++) header.put(row.get(i).trim(), i);
                } else if (!row.isEmpty()) {
                    consumer.accept(header, row);
                }
            }
        }
    }

    private static List<String> parseCsvLine(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (c == ',' && !inQuotes) {
                fields.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        fields.add(cur.toString().trim());
        return fields;
    }

    private static String col(List<String> row, Map<String, Integer> header, String name) {
        Integer idx = header.get(name);
        return (idx == null || idx < 0 || idx >= row.size()) ? "" : row.get(idx);
    }

    private static String formatDeparture(String raw) {
        if (raw.length() > 4 && raw.charAt(4) == ':') return "0" + raw.substring(0, 4);
        return raw.substring(0, Math.min(5, raw.length()));
    }

    private static int parseIntSafe(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
    }

    private static String sanitizeFileSlug(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private record TripRef(String slug, String scopedTripId, int zipOrder) {}

    private static class AgencyRegistryEntry {
        final String slug;
        final Set<String> rawIds = new LinkedHashSet<>();
        final Set<String> names = new LinkedHashSet<>();
        final Set<Integer> zipOrders = new TreeSet<>();

        AgencyRegistryEntry(String slug) {
            this.slug = slug;
        }
    }

    private static class RouteInfo {
        final String routeId, agencySlug, displayName, longName;
        RouteInfo(String routeId, String agencySlug, String displayName, String longName) {
            this.routeId = routeId; this.agencySlug = agencySlug; this.displayName = displayName; this.longName = longName;
        }
    }

    private static class TripRecord {
        final String scopedTripId, rawTripId, routeId, routeLabel, serviceId;
        final int zipOrder;
        String headsign;
        final List<StopTimeEntry> stopTimes = new ArrayList<>();
        final Set<String> seenStopSignatures = new HashSet<>();

        TripRecord(String scopedTripId, int zipOrder, String rawTripId, String routeId,
                   String routeLabel, String serviceId, String headsign) {
            this.scopedTripId = scopedTripId;
            this.zipOrder = zipOrder;
            this.rawTripId = rawTripId;
            this.routeId = routeId;
            this.routeLabel = routeLabel;
            this.serviceId = serviceId;
            this.headsign = headsign;
        }
    }

    private static class StopTimeEntry {
        final int seq;
        final String departure, stopId;
        StopTimeEntry(int seq, String departure, String stopId) { this.seq = seq; this.departure = departure; this.stopId = stopId; }
    }

    private static class ServiceProfile {
        final boolean[] activeDays = new boolean[7];
        boolean activeInWindow = false;

        boolean hasAnyOperatingDay() {
            for (boolean b : activeDays) {
                if (b) return true;
            }
            return false;
        }
    }
}
