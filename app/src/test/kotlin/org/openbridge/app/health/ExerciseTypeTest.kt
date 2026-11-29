package org.openbridge.app.health

import androidx.health.connect.client.records.ExerciseSessionRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/** The ids of the watch are those of watch-metrics.md, section 5; the two seen in the capture are 1001 and 11007. */
class ExerciseTypeTest {
    @Test
    fun mapsTheIdsOfTheWatchToThoseOfHealthConnect() {
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_WALKING, exerciseType(1001))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, exerciseType(1002))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, exerciseType(1008))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_BIKING, exerciseType(11007))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_HIKING, exerciseType(13001))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL, exerciseType(14001))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_YOGA, exerciseType(9002))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, exerciseType(15002))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL, exerciseType(15005))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_SKIING, exerciseType(16008))
    }

    @Test
    fun anIdItDoesNotKnowIsAnotherWorkout() {
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT, exerciseType(0))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT, exerciseType(99999))
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT, exerciseType(12345))
    }
}
