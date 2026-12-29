package edu.academic.workspace.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AnswerTextDeltasTest {
    @Test
    void streamsOnlyDecodedAnswerAcrossEscapesAndIgnoresCitationData() {
        var visible = new StringBuilder();
        var deltas = new AnswerTextDeltas(visible::append);
        deltas.accept("{\"metadata\":{\"answer\":\"not visible\"},\"ans");
        deltas.accept("wer\":\"第一行");
        assertThat(visible.toString()).isEqualTo("第一行");
        deltas.accept("\\");
        deltas.accept("n$\\\\frac{1}{2}$ \\uD8");
        deltas.accept("3D\\uDE00\",\"citations\":[1,2]}");
        assertThat(visible.toString()).isEqualTo("第一行\n$\\frac{1}{2}$ 😀");
    }
}
