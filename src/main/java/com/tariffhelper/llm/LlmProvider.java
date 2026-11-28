package com.tariffhelper.llm;

/** Which model answers the LLM calls. Chosen with {@code app.llm.provider} (any letter case). */
public enum LlmProvider {
    /** Hosted models through OpenRouter, Claude Sonnet by default. */
    OPENROUTER,
    /** Open-source Llama served by Ollama (or any OpenAI-compatible server). */
    LLAMA,
    OPENAI,
    ANTHROPIC,
    /** Placeholder answers, no external calls. */
    STUB
}
