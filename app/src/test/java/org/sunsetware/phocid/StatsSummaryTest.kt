package org.sunsetware.phocid

import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.sunsetware.phocid.stats.db.ActiveDayEntity
import org.sunsetware.phocid.stats.db.StatsDatabase
import org.sunsetware.phocid.stats.db.TrackDailyEntity
import org.sunsetware.phocid.stats.db.TrackEntity
import org.sunsetware.phocid.stats.db.TrackTotalsEntity
import org.sunsetware.phocid.stats.domain.StatsRange
import org.sunsetware.phocid.stats.domain.StatsRepository
import org.sunsetware.phocid.stats.domain.StatsSort

@RunWith(RobolectricTestRunner::class)
class StatsSummaryTest {
    private lateinit var db: StatsDatabase

    @Before
    fun setUp() {
        db =
            Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(),
                    StatsDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun repository() = StatsRepository(db, zoneId = { ZoneOffset.UTC })

    private suspend fun insertDailyTrack(
        uuid: String,
        days: List<Int>,
        playCount: Int = 1,
        millis: Long = 60_000,
    ): Long {
        val row =
            db.trackDao()
                .insert(
                    TrackEntity(
                        uuid = uuid,
                        title = uuid,
                        artist = "Artist",
                        album = "Album",
                        durationMillis = 180_000,
                        path = "",
                        createdAt = 1,
                    ),
                )
        db.dailyDao()
            .insertAll(
                days.map { day ->
                    TrackDailyEntity(
                        trackRowId = row,
                        epochDay = day,
                        playCount = playCount,
                        playedMillis = millis,
                        lastPlayedAt = day.toLong(),
                    )
                },
            )
        return row
    }

    @Test
    fun allTimeSummaryCountsActiveDaysFromGlobalTable() =
        runBlocking<Unit> {
            val trackRowId =
                db.trackDao()
                    .insert(
                        TrackEntity(
                            uuid = "track-uuid",
                            title = "Song",
                            artist = "Artist",
                            album = "Album",
                            durationMillis = 180_000,
                            path = "",
                            createdAt = 1,
                        ),
                    )
            db.totalsDao()
                .insertAll(
                    listOf(
                        TrackTotalsEntity(
                            trackRowId = trackRowId,
                            totalCount = 3,
                            totalMillis = 540_000,
                            firstPlayedAt = 1_000,
                            lastPlayedAt = 3_000,
                        ),
                    ),
                )
            db.dailyDao()
                .insertAll(
                    listOf(
                        TrackDailyEntity(
                            trackRowId = trackRowId,
                            epochDay = 20_000,
                            playCount = 2,
                            playedMillis = 360_000,
                            lastPlayedAt = 2_000,
                        ),
                        TrackDailyEntity(
                            trackRowId = trackRowId,
                            epochDay = 20_001,
                            playCount = 1,
                            playedMillis = 180_000,
                            lastPlayedAt = 3_000,
                        ),
                    ),
                )
            // 19_999 predates every daily row still on disk. Only the global table knows about it.
            db.activeDayDao()
                .insertAll(
                    listOf(
                        ActiveDayEntity(19_999),
                        ActiveDayEntity(20_000),
                        ActiveDayEntity(20_001),
                    ),
                )

            val summary = StatsRepository(db).summary(StatsRange.ALL).first()

            assertThat(summary.plays).isEqualTo(3)
            assertThat(summary.millis).isEqualTo(540_000)
            assertThat(summary.touchedTracks).isEqualTo(1)
            assertThat(summary.listenedTracks).isEqualTo(1)
            assertThat(summary.activeDays).isEqualTo(3)
        }

    @Test
    fun currentStreakIsNotLimitedByTheDailyRetentionWindow() =
        runBlocking<Unit> {
            val today = LocalDate.now().toEpochDay().toInt()
            val days = (today - 1_199..today).map { ActiveDayEntity(it) }
            db.activeDayDao().insertAll(days)

            assertThat(StatsRepository(db).currentStreak()).isEqualTo(1_200)
        }

    @Test
    fun daySummarySeparatesTouchedAndCountedTracks() =
        runBlocking<Unit> {
            val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
            insertDailyTrack("counted", listOf(today), playCount = 1, millis = 60_000)
            insertDailyTrack("touched-only", listOf(today), playCount = 0, millis = 1_000)

            val summary = repository().summary(StatsRange.TODAY).first()
            assertThat(summary.plays).isEqualTo(1)
            assertThat(summary.touchedTracks).isEqualTo(2)
            assertThat(summary.listenedTracks).isEqualTo(2)
            assertThat(summary.countedTracks).isEqualTo(1)

            val day = repository().dailyTrend(StatsRange.TODAY).first().single()
            assertThat(day.touchedTracks).isEqualTo(2)
            assertThat(day.listenedTracks).isEqualTo(2)
            assertThat(day.countedTracks).isEqualTo(1)
        }

    @Test
    fun dailyTrendDerivesBoundariesForLegacyRows() =
        runBlocking<Unit> {
            val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
            insertDailyTrack("legacy", listOf(today), playCount = 1, millis = 60_000)

            val day = repository().dailyTrend(StatsRange.TODAY).first().single()
            val date = LocalDate.ofEpochDay(day.epochDay.toLong())

            assertThat(day.dayStartMs)
                .isEqualTo(date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            assertThat(day.dayEndMs)
                .isEqualTo(date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            assertThat(day.utcOffsetMinutes).isEqualTo(0)
        }

    @Test
    fun zeroLengthSkipIsTouchedButNotListened() =
        runBlocking<Unit> {
            val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
            insertDailyTrack("skipped", listOf(today), playCount = 0, millis = 0)

            val summary = repository().summary(StatsRange.TODAY).first()

            assertThat(summary.touchedTracks).isEqualTo(1)
            assertThat(summary.listenedTracks).isEqualTo(0)
            assertThat(summary.countedTracks).isEqualTo(0)
        }

    @Test
    fun futureDaysAreExcludedFromEveryRangeProjection() =
        runBlocking<Unit> {
            // One dataset, three projections: a day after the local today must reach neither the
            // range summary, the top-track list nor the daily trend, while a past day must stay.
            val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
            val pastRow =
                insertDailyTrack("past", listOf(today - 1), playCount = 1, millis = 60_000)
            val todayRow = insertDailyTrack("today", listOf(today), playCount = 2, millis = 120_000)
            insertDailyTrack("future", listOf(today + 1), playCount = 4, millis = 240_000)

            val summary = repository().summary(StatsRange.DAYS_7).first()
            assertThat(summary.plays).isEqualTo(3)
            assertThat(summary.millis).isEqualTo(180_000)
            assertThat(summary.activeDays).isEqualTo(2)

            // The future row has the highest play count, so it would sort first if it leaked in.
            val entries = repository().topTracks(StatsRange.DAYS_7, StatsSort.PLAYS).first()
            assertThat(entries.map { it.trackRowId }).containsExactlyInAnyOrder(todayRow, pastRow)

            val days = repository().dailyTrend(StatsRange.ALL).first()
            assertThat(days.map { it.epochDay }).containsExactly(today - 1, today)
        }

    @Test
    fun allTimeSummaryStillCountsActiveDaysInTheTargetFuture() =
        runBlocking<Unit> {
            val today = LocalDate.now(ZoneOffset.UTC).toEpochDay().toInt()
            db.activeDayDao().insertAll(listOf(ActiveDayEntity(today), ActiveDayEntity(today + 1)))

            val summary = repository().summary(StatsRange.ALL).first()

            // active_days is lifetime history and may legitimately hold days ahead of this
            // device after a cross-timezone restore. ALL must not hide them.
            assertThat(summary.activeDays).isEqualTo(2)
        }
}
