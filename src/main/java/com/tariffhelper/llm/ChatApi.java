package com.tariffhelper.llm;

/** One chat call to a model provider (Anthropic, OpenRouter, OpenAI or Llama). Shared by every LLM-backed client. */
public interface ChatApi {

    String model();

    /** Token limit configured for this provider. Each call may pass its own limit to {@link #send}. */
    int maxTokens();

    /** Sends one user message and returns the text of the answer (may be empty). Throws LlmException on failure. */
    String send(String system, String user, int maxTokens);

    /** True when this provider can read an uploaded PDF or picture directly (see {@link #sendFile}). */
    default boolean supportsFiles() {
        return false;
    }

    /**
     * Sends one user message together with a PDF or a picture and returns the text of the answer.
     *
     * @param mediaType application/pdf, image/jpeg, image/png, image/webp or image/gif
     * @throws LlmException on failure, and always for a provider that does not support files
     */
    default String sendFile(String system, String user, String mediaType, byte[] file, int maxTokens) {
        throw new LlmException("This AI provider cannot read files");
    }
}
