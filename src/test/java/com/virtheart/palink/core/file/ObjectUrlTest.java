package com.virtheart.palink.core.file;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ObjectUrlTest {

    @Test
    void endpoint带不带尾斜杠都只拼一次() {
        assertThat(new ObjectUrl("https://oss.example.com/", "cue").publicUrl("users/19/a.png"))
            .isEqualTo("https://oss.example.com/cue/users/19/a.png");
        assertThat(new ObjectUrl("https://oss.example.com", "cue").publicUrl("users/19/a.png"))
            .isEqualTo("https://oss.example.com/cue/users/19/a.png");
    }
}
