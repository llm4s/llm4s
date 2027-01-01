# LLM4S Contribution: Add Prompt Cache Support to Java API

## Objective

Expose the existing Scala `PromptCache` functionality through the LLM4S Java facade.

Currently, Scala developers can configure prompt caching through `CompletionOptions`, but Java developers cannot configure it through `JCompletionOptions`.

Our objective is to bridge this gap without changing the existing core caching implementation or provider-specific caching logic.

---

# 1. Understand the Existing Architecture

Before writing code, understand how the existing implementation works.

### Files to study

| File | What to understand |
|---|---|
| `modules/core/src/main/scala/org/llm4s/llmconnect/model/PromptCache.scala` | How prompt caching is represented in Scala |
| `modules/core/src/main/scala/org/llm4s/llmconnect/model/CompletionOptions.scala` | How PromptCache is included in completion options |
| `modules/java-api/src/main/scala/org/llm4s/javaapi/JThinking.scala` | How a Scala model is wrapped for Java |
| `modules/java-api/src/main/scala/org/llm4s/javaapi/JCompletionOptions.scala` | How Java-facing options are converted into core options |
| `modules/java-api/src/main/java/org/llm4s/javaapi/JServiceTier.java` | How Java enums are defined |
| `modules/java-api/src/test/scala/org/llm4s/javaapi/JCompletionOptionsSpec.scala` | How Java settings are tested against the underlying core model |

### Concepts to understand

- What is `PromptCache`?
- What are its `Scope` and `Ttl` types?
- How does `JThinking` wrap an existing Scala model?
- How does the Java facade convert Java objects into Scala objects?
- How does the `JCompletionOptions.Builder` work?
- How does the test verify that a Java configuration reaches the underlying core model?

**Completion criteria:** Understand the existing flow from Java builder → Java facade → Scala core model.

---

# 2. Create Java Prompt Cache Enums

We need two Java enums representing the existing Scala prompt-cache configuration.

### File 1: Create

`modules/java-api/src/main/java/org/llm4s/javaapi/JPromptCacheScope.java`

Expected enum values:

- `SYSTEM`
- `TOOLS`
- `CONVERSATION`

These represent the parts of a prompt that can be cached.

### File 2: Create

`modules/java-api/src/main/java/org/llm4s/javaapi/JPromptCacheTtl.java`

Expected enum values:

- `SHORT`
- `LONG`

These represent the cache lifetime options.

### What to understand

- How Java enums work.
- How Java enum values map to Scala enum values.
- Why we expose Java-friendly names instead of exposing Scala types directly.

**Completion criteria:**
- Both enum files exist.
- Enum values match the expected configuration.
- Understand how each Java enum will map to its Scala equivalent.

---

# 3. Implement JPromptCache

### File to create

`modules/java-api/src/main/scala/org/llm4s/javaapi/JPromptCache.scala`

This is the Java-facing wrapper around the existing Scala `PromptCache`.

### Requirements

**A. Create a wrapper**

The class should hold an instance of the core Scala `PromptCache`.

Do not recreate the caching logic. Reuse the existing core model.

**B. Implement the default factory**

Expose:

`JPromptCache.defaults()`

It should use the existing core:

`PromptCache.default`

**C. Implement the custom factory**

Expose:

`JPromptCache.of(Set<JPromptCacheScope>, JPromptCacheTtl)`

It should:

1. Accept a Java Set of scopes.
2. Accept a Java TTL enum.
3. Convert the Java values into their corresponding Scala values.
4. Construct the underlying core `PromptCache`.
5. Return a `JPromptCache` wrapper.

**D. Implement input validation**

| Input | Expected behaviour |
|---|---|
| Null scope set | Throw `NullPointerException` |
| Null TTL | Throw `NullPointerException` |
| Empty scope set | Throw `IllegalArgumentException` |

**E. Implement object methods**

Implement:

- `equals`
- `hashCode`
- `toString`

Follow the conventions used by `JThinking`.

### What to understand

- Scala-to-Java interoperability.
- Java collections and Scala collections conversion.
- Factory methods.
- Encapsulation and wrapper classes.
- Input validation.
- Equality and hash-code contracts.

**Completion criteria:**
- `JPromptCache` exists.
- Both factory methods are implemented.
- Java values correctly map to the existing core model.
- Validation is implemented.
- Object methods are implemented.

---

# 4. Integrate Prompt Cache into JCompletionOptions

### File to modify

`modules/java-api/src/main/scala/org/llm4s/javaapi/JCompletionOptions.scala`

This is the most important integration step.

We need Java developers to configure prompt caching through the existing completion options builder.

### A. Add the builder method accepting JPromptCache

Add:

`promptCache(JPromptCache)`

This should allow direct configuration.

### B. Add the Optional overload

Add:

`promptCache(Optional<JPromptCache>)`

This should support Java Optional values.

Important behaviour:

- `Optional.of(cache)` configures the cache.
- `Optional.empty()` clears the previously configured cache.
- A null Optional should follow the facade's existing null-validation conventions.

### C. Add an accessor

Expose:

`promptCache()`

Expected return type:

`Optional<JPromptCache>`

This allows Java developers to retrieve the currently configured prompt cache.

### D. Update the underlying conversion

Make sure the Java wrapper converts its `JPromptCache` into the original Scala `PromptCache`.

The resulting core `CompletionOptions.promptCache` must contain the same configuration that a Scala caller would have supplied.

### E. Update toString

Include prompt-cache information in the `JCompletionOptions` string representation.

### What to understand

- Builder pattern.
- Method overloading.
- Java Optional.
- Scala Option.
- Conversion between Java facade models and Scala core models.
- Immutable configuration objects.

**Completion criteria:**
- Both builder overloads exist.
- Accessor exists.
- Optional.empty clears the configuration.
- Underlying core CompletionOptions receives the correct PromptCache.
- toString includes promptCache.

---

# 5. Create JPromptCacheSpec

### File to create

`modules/java-api/src/test/scala/org/llm4s/javaapi/JPromptCacheSpec.scala`

Create tests for the new wrapper independently.

### Test cases

1. Default factory:
   - Verify `JPromptCache.defaults()` uses the core default configuration.

2. Custom factory:
   - Verify all scopes map correctly.
   - Verify both TTL values map correctly.

3. Equality:
   - Verify two equivalent configurations are equal.
   - Verify different configurations are not incorrectly treated as equal.

4. Hash code:
   - Verify equal objects have equal hash codes.

5. toString:
   - Verify the string representation contains the expected configuration.

**Completion criteria:** The wrapper has independent coverage for its factories and object behaviour.

---

# 6. Extend JCompletionOptionsSpec

### File to modify

`modules/java-api/src/test/scala/org/llm4s/javaapi/JCompletionOptionsSpec.scala`

Extend the existing completion-options tests.

### Test cases

**A. Every scope and TTL reaches the core model**

Test all three scopes:

- SYSTEM
- TOOLS
- CONVERSATION

Test both TTL values:

- SHORT
- LONG

Verify the resulting core `CompletionOptions.promptCache` contains the matching configuration.

**B. Empty Optional clears the cache**

1. Configure a prompt cache.
2. Pass `Optional.empty()`.
3. Verify that the resulting configuration has no prompt cache.

**C. Accessor test**

Configure a prompt cache and retrieve it using:

`options.promptCache()`

Verify the returned Optional contains the expected configuration.

**D. Empty scope validation**

Verify that an empty Java Set throws `IllegalArgumentException`.

**E. Null validation**

Verify that null scope sets and null TTL values are rejected with `NullPointerException`.

**Completion criteria:** All new builder behaviours and Java-to-core conversions have test coverage.

---

# 7. Update Java Documentation

### File to modify

`docs/guide/java.md`

Locate the **Completion options** section around line 375.

### What to add

Document:

1. What prompt caching is.
2. How Java developers configure it.
3. How to use `JPromptCache.defaults()`.
4. How to use `JPromptCache.of()`.
5. How to specify scopes and TTL.
6. How to integrate it with `JCompletionOptions.builder()`.

Include a Java code example showing prompt-cache configuration.

### Documentation reference

Link to:

`docs/guide/cost-controls.md`

Explain that caching support depends on the provider and that readers should consult the cost-controls guide for provider-specific details.

### What to understand

- How the existing Java API documentation is structured.
- How code examples are presented.
- How documentation links to other guides.

**Completion criteria:** A Java developer can understand and use the new prompt-cache functionality from the documentation alone.

---

# 8. Add Changelog Fragment

### File to create

`changelog.d/java-kotlin/<issue>.md`

Replace `<issue>` with the actual issue number.

### Expected content

Add one entry under the Added category describing:

- Java API support for configuring prompt caching through JPromptCache and JCompletionOptions.

Follow the formatting conventions of existing changelog fragments.

**Completion criteria:** The changelog fragment exists and follows the repository's conventions.

---

# 9. Final Implementation Review

Before running the test suite, review the complete implementation.

### Files created

- [ ] `JPromptCacheScope.java`
- [ ] `JPromptCacheTtl.java`
- [ ] `JPromptCache.scala`
- [ ] `JPromptCacheSpec.scala`
- [ ] `changelog.d/java-kotlin/<issue>.md`

### Files modified

- [ ] `JCompletionOptions.scala`
- [ ] `JCompletionOptionsSpec.scala`
- [ ] `docs/guide/java.md`

### Functional review

- [ ] Java enums correctly represent Scala scope and TTL values.
- [ ] JPromptCache wraps the existing core PromptCache.
- [ ] Default factory works with the core default.
- [ ] Custom factory converts all values correctly.
- [ ] Null and empty inputs are validated.
- [ ] equals, hashCode and toString are implemented.
- [ ] Both promptCache builder overloads are implemented.
- [ ] Optional.empty clears the configuration.
- [ ] Accessor returns the correct Optional.
- [ ] Core CompletionOptions receives the correct PromptCache.
- [ ] Documentation is updated.
- [ ] Changelog fragment is added.

---

# 10. Final Testing and Verification

**Do not start this section until every implementation step above is complete.**

Once all files have been created and modified, run the verification commands.

### A. Run targeted tests

```bash
sbt "javaApi/testOnly org.llm4s.javaapi.JCompletionOptionsSpec org.llm4s.javaapi.JPromptCacheSpec"
```

### B. Run the complete Java API test suite

```bash
sbt javaApi/test
```

This also verifies the Java documentation tests.

### C. Run formatting

```bash
sbt scalafmtAll
```

### D. Run static checks

```bash
sbt scalafixAll
```

### E. Inspect the final changes

```bash
git status
git diff
```

Review the changes to ensure no unrelated files were modified.

### F. Commit with DCO sign-off

```bash
git add .
git commit -s -m "Add prompt cache support to Java API"
```

---

# Contribution Completion Criteria

The contribution is complete when:

1. Java developers can configure prompt caching through JPromptCache.
2. JCompletionOptions supports prompt-cache configuration.
3. Java configurations reach the underlying Scala core model correctly.
4. All requested tests pass.
5. Documentation and changelog are updated.
6. Formatting and static checks pass.
7. The commit is signed off using the DCO.

Afterward, follow the issue instructions to announce that you are taking the task in Discord's #pr-review channel and submit your PR.

---

# Our Working Method

We will work through this README sequentially.

For every step:

1. Understand the existing code and the problem being solved.
2. Identify the exact implementation required.
3. Implement the code.
4. Review and understand what was written.
5. Mark the step complete.
6. Move to the next step.

We will not jump ahead or run the complete verification suite prematurely.

**The immediate starting point is Section 1: Understanding the existing architecture.**

Our goal is not just to make the tests pass. It is to understand the architecture well enough to make a clean, maintainable contribution that LLM4S maintainers can review and merge.