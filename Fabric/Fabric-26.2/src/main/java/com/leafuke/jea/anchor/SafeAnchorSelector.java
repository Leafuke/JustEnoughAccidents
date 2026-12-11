package com.leafuke.jea.anchor;

import com.leafuke.minebackup.api.v2.BackupDetail;
import com.leafuke.minebackup.api.v2.BackupId;
import com.leafuke.minebackup.api.v2.BackupReference;
import com.leafuke.minebackup.api.v2.BackupView;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

final class SafeAnchorSelector {
    private static final Pattern LEGACY_LABEL = Pattern.compile(
            "^\\[[^\\[\\]]+]\\[(\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2})\\](.+)\\."
                    + "(7z|zip|tar|gz|gzip|xz|bz2|bzip2|zst|zstd)$", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter LEGACY_TIME = DateTimeFormatter
            .ofPattern("uuuu-MM-dd_HH-mm-ss").withResolverStyle(ResolverStyle.STRICT);
    private static final Comparator<Anchor> ORDER = Comparator.comparing(Anchor::createdAt)
            .thenComparing(anchor -> anchor.reference().backupId().value());

    private SafeAnchorSelector() {
    }

    static Catalog read(BackupView result, UUID domain, ZoneId legacyZone, OptionalLong bindingGeneration) {
        if (result.failure().isPresent()) {
            throw new IllegalStateException("Safe anchor catalog failed: " + result.failure().orElseThrow().code());
        }
        var active = result.active().map(BackupView.Branch::reference);
        var viewed = result.viewed().map(BackupView.Branch::reference);
        if (result.scope() == BackupView.Scope.ALL_BRANCHES || result.divergent() || !active.equals(viewed)
                || result.scope() == BackupView.Scope.FLAT && active.isPresent()
                || result.scope() == BackupView.Scope.BRANCH && active.isEmpty() && !result.entries().isEmpty()) {
            throw new IllegalStateException("Safe anchor catalog does not identify an unambiguous active branch");
        }
        if (active.isPresent() && !active.orElseThrow().domainId().equals(domain)) {
            throw new IllegalStateException("Safe anchor catalog belongs to a different backend");
        }

        String target = active.map(branch -> branch.targetRef()).orElse(null);
        var ready = new HashSet<BackupId>();
        var seen = new HashSet<BackupId>();
        var anchors = new ArrayList<Anchor>();
        for (var entry : result.entries()) {
            var ref = entry.reference();
            if (target == null) {
                target = ref.targetRef();
            }
            if (!ref.domainId().equals(domain) || !ref.targetRef().equals(target)
                    || !ref.backupId().equals(entry.detail().backupId()) || !seen.add(ref.backupId())) {
                throw new IllegalStateException("Safe anchor catalog contains inconsistent archive references");
            }
            if (entry.local() && entry.ready()) {
                ready.add(ref.backupId());
                asAnchor(entry, result.scope() == BackupView.Scope.FLAT, legacyZone).ifPresent(anchors::add);
            }
        }
        var scope = new Scope(domain, Optional.ofNullable(target), active.map(branch -> branch.branchId()),
                result.scope(), bindingGeneration);
        return new Catalog(scope, result.revision(), Set.copyOf(ready), List.copyOf(anchors));
    }

    private static Optional<Anchor> asAnchor(BackupView.Entry entry, boolean legacy, ZoneId zone) {
        BackupDetail detail = entry.detail();
        var comment = detail.comment().map(String::strip).filter(value -> !value.isEmpty());
        var label = legacy ? detail.label().flatMap(SafeAnchorSelector::legacyLabel) : Optional.<LegacyLabel>empty();
        if (!comment.or(() -> label.flatMap(LegacyLabel::comment)).filter(SafeAnchorSelector::isMarker).isPresent()) {
            return Optional.empty();
        }
        if (detail.createdAt().isPresent()) {
            return detail.createdAt().map(at -> new Anchor(entry.reference(), at, false));
        }
        return label.flatMap(value -> legacyTimestamp(value.time(), zone))
                .map(at -> new Anchor(entry.reference(), at, true));
    }

    private static boolean isMarker(String value) {
        return SafeAnchorProtocol.COMMENT.equals(value) || "JEA SAFE".equals(value);
    }

    private static Optional<LegacyLabel> legacyLabel(String value) {
        var match = LEGACY_LABEL.matcher(value);
        if (!match.matches()) {
            return Optional.empty();
        }
        String body = match.group(2);
        int start = body.lastIndexOf(" [");
        var comment = start >= 0 && body.endsWith("]")
                ? Optional.of(body.substring(start + 2, body.length() - 1).strip()) : Optional.<String>empty();
        return Optional.of(new LegacyLabel(match.group(1), comment));
    }

    private static Optional<Instant> legacyTimestamp(String value, ZoneId zone) {
        try {
            var local = LocalDateTime.parse(value, LEGACY_TIME);
            var offsets = zone.getRules().getValidOffsets(local);
            return offsets.size() == 1 ? Optional.of(local.toInstant(offsets.getFirst())) : Optional.empty();
        } catch (DateTimeException invalid) {
            return Optional.empty();
        }
    }

    record Scope(UUID domain, Optional<String> target, Optional<UUID> branch, BackupView.Scope kind,
                 OptionalLong bindingGeneration) {
        boolean matchesWrite(Scope after, boolean exactCreatedArchive) {
            if (equals(after)) {
                return true;
            }
            // The first archive can supply source/branch identity absent in an empty catalog.
            return exactCreatedArchive && domain.equals(after.domain) && kind == after.kind
                    && bindingGeneration.equals(after.bindingGeneration)
                    && target.isEmpty() && branch.isEmpty();
        }
    }

    record Catalog(Scope scope, String revision, Set<BackupId> ready, List<Anchor> anchors) {
        Optional<Anchor> latestBefore(Instant incidentAt) {
            return anchors.stream().filter(anchor -> anchor.precedes(incidentAt)).max(ORDER);
        }

        Optional<Anchor> latestAt(Instant now, Optional<BackupId> archive) {
            return anchors.stream().filter(anchor -> !anchor.createdAt().isAfter(now))
                    .filter(anchor -> archive.isEmpty() || archive.orElseThrow().equals(anchor.reference().backupId()))
                    .max(ORDER);
        }
    }

    record Anchor(BackupReference reference, Instant createdAt, boolean legacyTimestamp) {
        boolean precedes(Instant incidentAt) {
            return legacyTimestamp ? !createdAt.plusSeconds(1).isAfter(incidentAt) : createdAt.isBefore(incidentAt);
        }
    }

    private record LegacyLabel(String time, Optional<String> comment) {
    }
}
