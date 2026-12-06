package com.ymid.wakeonlan.voice;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withText;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class VoiceOnlyActivityTest {

    @Test
    public void launches_showsVoiceBridgeSetup() {
        try (ActivityScenario<VoiceOnlyActivity> ignored =
                     ActivityScenario.launch(VoiceOnlyActivity.class)) {
            onView(withText("RE:Vision")).check(matches(isDisplayed()));
            onView(withText("Открыть настройки специальных возможностей"))
                    .check(matches(isDisplayed()));
        }
    }
}
