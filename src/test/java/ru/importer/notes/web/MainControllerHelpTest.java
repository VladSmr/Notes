package ru.importer.notes.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class MainControllerHelpTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void helpPage_returns200_andContainsKeyPhrases() throws Exception {
        mockMvc.perform(get("/help"))
                .andExpect(status().isOk())
                // Structural checks (HTML IDs, ASCII tokens) — avoid encoding noise in CI console
                .andExpect(content().string(org.hamcrest.Matchers.containsString("title>Помощь")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"methods\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id=\"token\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("kp-ratings-")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/notes/main")));
    }
}