/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

/**
 * Well-known protocol identifiers; the String-based model API remains open for new providers.
 *
 * @author kongweiguang
 */
public final class ModelApi {
    /** OpenAI chat completions protocol. */
    public static final String OPENAI_COMPLETIONS = "openai-completions";
    /** OpenAI responses protocol. */
    public static final String OPENAI_RESPONSES = "openai-responses";
    /** Anthropic messages protocol. */
    public static final String ANTHROPIC_MESSAGES = "anthropic-messages";
    /** Google Gemini native generative language protocol. */
    public static final String GOOGLE_GEMINI = "google-gemini";
    /** Programmatic local mock protocol. */
    public static final String MOCK = "mock";

    /** Prevents instantiation of this constants holder. */
    private ModelApi() {
    }
}
