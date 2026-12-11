package com.leafuke.jea.anchor;

import com.leafuke.minebackup.api.v2.BackupDetail;
import com.leafuke.minebackup.api.v2.BackupId;
import com.leafuke.minebackup.api.v2.BackupReference;
import com.leafuke.minebackup.api.v2.BackupView;
import com.leafuke.minebackup.api.v2.BranchRef;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafeAnchorSelectorTest {
    private static final UUID DOMAIN = UUID.randomUUID();
    private static final Instant INCIDENT = Instant.parse("2026-08-19T10:45:00Z");
    private static final BackupView.Branch ACTIVE =
            new BackupView.Branch(new BranchRef(DOMAIN, "source", UUID.randomUUID()), "main");

    @Test
    void selectsLatestReadyLocalAnchorStrictlyBeforeIncident() {
        var entries = List.of(
                entry("old", "2026-08-19T10:00:00Z", "[JEA SAFE]", null, true, true),
                entry("tied-a", "2026-08-19T10:30:00Z", "[JEA SAFE]", null, true, true),
                entry("tied-z", "2026-08-19T10:30:00Z", "JEA SAFE", null, true, true),
                entry("cloud", "2026-08-19T10:32:00Z", "[JEA SAFE]", null, false, true),
                entry("partial", "2026-08-19T10:33:00Z", "[JEA SAFE]", null, true, false),
                entry("same", "2026-08-19T10:45:00Z", "[JEA SAFE]", null, true, true),
                entry("later", "2026-08-19T10:46:00Z", "[JEA SAFE]", null, true, true));
        assertEquals("tied-z", id(read(active(entries), ZoneOffset.UTC), INCIDENT));
    }

    @Test
    void typedCommentAndCreatedAtTakePrecedenceOverTheLabel() {
        String label = "[Full][2026-08-19_10-25-00]World [[JEA SAFE]].7z";
        var inconsistent = entry("incorrect", "2026-08-19T10:30:00Z", "[JEA] lava", label, true, true);
        var future = entry("future", "2026-08-19T10:46:00Z", "[JEA SAFE]", label, true, true);
        var nearMatch = entry("extra", "2026-08-19T10:30:00Z", "[JEA SAFE] extra", label, true, true);
        var catalog = read(flat(List.of(inconsistent, future, nearMatch)), ZoneOffset.UTC);

        assertTrue(catalog.latestBefore(INCIDENT).isEmpty());
    }

    @Test
    void fallbackRecognizesBothLegacyNotesOnlyInStandardFlatLabels() {
        var old = entry("old", null, null, "[Full][2026-08-19_10-20-00]World [[JEA SAFE]].7z", true, true);
        var newer = entry("newer", null, null, "[Inc][2026-08-19_10-30-00]World [JEA SAFE].zip", true, true);
        var invalid = entry("invalid", null, "[JEA SAFE]", "World [JEA SAFE].7z", true, true);
        var notAnAnchor = entry("note", null, null, "[Inc][2026-08-19_10-40-00]World [old JEA SAFE].7z", true, true);
        var rows = List.of(old, newer, invalid, notAnAnchor);
        assertEquals("newer", id(read(flat(rows), ZoneOffset.UTC), INCIDENT));
        assertTrue(read(active(rows), ZoneOffset.UTC).latestBefore(INCIDENT).isEmpty());
    }

    @Test
    void legacyTimestampMustBeUnambiguousAndBeforeTheIncidentSecond() {
        var ambiguous = entry("dst", null, null, "[F][2026-11-01_01-30-00]World [JEA SAFE].7z", true, true);
        var overlap = read(flat(List.of(ambiguous)), ZoneId.of("America/New_York"));
        assertTrue(overlap.latestBefore(Instant.parse("2026-11-01T10:00:00Z")).isEmpty());

        var sameSecond = entry("same-second", null, null,
                "[F][2026-08-19_10-45-00]World [JEA SAFE].7z", true, true);
        var catalog = read(flat(List.of(sameSecond)), ZoneOffset.UTC);
        assertTrue(catalog.latestBefore(INCIDENT.plusMillis(800)).isEmpty());
        assertEquals("same-second", id(catalog, INCIDENT.plusSeconds(1)));
    }

    @Test
    void rejectsDivergentOtherBranchAndMixedSourceViews() {
        var other = new BackupView.Branch(new BranchRef(DOMAIN, "source", UUID.randomUUID()), "other");
        var wrongSource = new BackupView.Entry(new BackupReference(DOMAIN, "wrong", BackupId.of("wrong")),
                new BackupDetail(BackupId.of("wrong"), Optional.empty(), Optional.empty(), Optional.empty()),
                true, true);
        assertThrows(IllegalStateException.class, () -> read(new BackupView(
                BackupView.Scope.ALL_BRANCHES, Optional.empty(), Optional.empty(), false, "", List.of(),
                Optional.empty()), ZoneOffset.UTC));
        assertThrows(IllegalStateException.class, () -> read(new BackupView(
                BackupView.Scope.BRANCH, Optional.of(ACTIVE), Optional.of(other), false, "", List.of(),
                Optional.empty()), ZoneOffset.UTC));
        assertThrows(IllegalStateException.class, () -> read(new BackupView(
                BackupView.Scope.BRANCH, Optional.of(ACTIVE), Optional.of(ACTIVE), true, "", List.of(),
                Optional.empty()), ZoneOffset.UTC));
        assertThrows(IllegalStateException.class, () ->
                read(active(List.of(wrongSource)), ZoneOffset.UTC));
    }

    private static SafeAnchorSelector.Catalog read(BackupView view, ZoneId zone) {
        return SafeAnchorSelector.read(view, DOMAIN, zone, OptionalLong.of(1));
    }

    private static String id(SafeAnchorSelector.Catalog catalog, Instant at) {
        return catalog.latestBefore(at).orElseThrow().reference().backupId().value();
    }

    private static BackupView active(List<BackupView.Entry> entries) {
        return new BackupView(BackupView.Scope.BRANCH, Optional.of(ACTIVE), Optional.of(ACTIVE), false, "r1",
                entries, Optional.empty());
    }

    private static BackupView flat(List<BackupView.Entry> entries) {
        return new BackupView(BackupView.Scope.FLAT, Optional.empty(), Optional.empty(), false, "",
                entries, Optional.empty());
    }

    private static BackupView.Entry entry(
            String id, String created, String comment, String label, boolean local, boolean ready) {
        var reference = new BackupReference(DOMAIN, "source", BackupId.of(id));
        var detail = new BackupDetail(reference.backupId(), Optional.ofNullable(created).map(Instant::parse),
                Optional.ofNullable(comment), Optional.ofNullable(label));
        return new BackupView.Entry(reference, detail, local, ready);
    }
}
