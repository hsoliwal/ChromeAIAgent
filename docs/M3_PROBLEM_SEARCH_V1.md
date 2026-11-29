# M3 problem-reference search v1 — proposed additive contract

Status: independent, read-only Java 21/JNI indexing layer. This is not a scraper, challenge-solution corpus, model provider, browser tool, or Maven lifecycle change. Existing Java agent public interfaces and Chrome extension behavior are locked.

## Ownership, donor semantics, provenance

`hsoliwal/ChromeAIAgent` owns the bounded, immutable search index and optional JNI posting-list intersection. `hsoliwal/ChromeLLM` owns model inference; `hsoliwal/maven` owns Maven execution; `hsoliwal/com.synexia` owns canonical atomization/recipe promotion. No new owner duplicates any existing contract. Public problem descriptions at LeetCode, HackerRank and GeeksforGeeks are **algorithm references** only. The seed catalogue contains original metadata and verified outbound URLs, not copied solutions, descriptions, test inputs, editorial content or protected user submissions. Respect each service's terms; the search index works on locally supplied, licensed metadata and never fetches from the network.

## API and invariants

* `ProblemReference(source, id, category, title, tags, uri)` stores only original metadata. Sources are `LEETCODE`, `HACKERRANK`, `GEEKSFORGEEKS`; exact HTTPS origin and canonical source/id path are validated per source, and no credentials, fragments, or noncanonical origin are accepted. Slugs and titles are bounded ASCII, tags are immutable sorted slugs. At most sixteen tags are admitted from the actual traversal, so growth after the initial size check cannot exceed the limit; within-limit growth retains its observed tags. Duplicate `(source,id)` records fail.
* `ProblemSearchIndex(Collection<ProblemReference>)` accepts up to 4096 records and canonicalizes them by source/id before indexing. It checks the caller's size before allocation and the copied snapshot's size before sorting or building postings, so growth during copying cannot admit an oversized index. A within-limit snapshot remains valid, including growth from an empty collection. It indexes title/category/tag tokens into sorted, unique integer postings. No corpus writes or network calls occur. Input permutation produces the same records and result order.
* `search(String query, Source sourceOrNull, String categoryOrNull, int limit)` permits empty query only with a filter; at most 16 query terms and 256 query characters. A final `*` on a term means prefix matching (minimum two characters); prefix vocabulary expansion exceeding 128 terms is refused rather than truncated. Duplicate terms are eliminated. Unknown source/category return empty results. `limit` must be 1..100.
* Query terms are AND-combined. Prefix expansions are OR-combined within one term. Source/category filters intersect with candidates before ranking. Scoring uses per-term weights: title 8, category 4, tags 2; multiple matched tokens in the same field count once per query term. Ordering is score descending, then source enum order, then ID ascending. All returned result objects and collections are immutable.
* Ranking retains at most `limit` document IDs and scores in primitive arrays, with the worst retained match at the heap root. It creates `Hit` objects only for returned records. For `M` matching records and requested limit `K`, ranking takes O(M log(K + 1)) work and O(K) auxiliary storage. Canonical document IDs preserve the existing source/id tie order. Posting resolution, query limits and weighting are unchanged.
* `PostingIntersection.intersect(left,right)` accepts two strictly increasing nonnegative integer arrays (at most 4096 elements each), returns ascending unique intersection; Java reference is linear two-pointer. `NativePostingIntersection.load(absoluteLibrary)` is explicit. Native calls prevalidate arrays via Java, use JNI `jintArray`, and must produce byte-for-byte identical output, without implicit native fallback. The native entry also checks capacity and validates the copied posting contents, so caller mutation between Java validation and JNI copying cannot introduce unchecked ordering. Native allocation failure becomes Java `OutOfMemoryError`; a C++ allocation exception cannot escape the JNI entry.
* No untrusted model output authorizes execution, downloads, writes, cross-origin requests or tool registration. No speed claims until repeatable benchmark measures net JNI call overhead.
* `ProblemCatalogueTsv.load(approvedAbsolutePath)` reads only an explicitly provided existing regular, non-symlink UTF-8 TSV <=2 MiB. Header: `source\tid\tcategory\ttitle\ttags\turl`; source values are `leetcode`, `hackerrank`, `geeksforgeeks`; `tags` is a comma-delimited set of lowercase slugs. Reject byte-order marks, malformed UTF-8, noncanonical sources/columns/URLs, duplicate source/ID, more than 4096 rows and oversize input. Reading does not fetch the referenced URL. Empty corpus is permitted. All rows are validated before returning a list. The initial size admission is followed by a bounded read of at most 2,097,153 bytes, including the one-byte overflow probe, so subsequent growth cannot trigger an unbounded read or a buffer sized from the grown file. The staging buffer is about 2 MiB even for a small catalogue. On the tested Java 21 default filesystem provider, valid input and the caller interrupt flag are preserved for an already-interrupted caller; valid growth after a channel-size snapshot is still consumed. The stream closes before capacity and decoding checks. This does not promise an atomic snapshot of a concurrently modified file.
* `ProblemSearchMain` is a no-network, read-only console frontend. It accepts optional `--tsv=/absolute/path`, `--source=leetcode|hackerrank|geeksforgeeks`, `--category=slug`, `--limit=1..100`, followed by zero or more query terms; an empty query requires a filter. The default corpus is the eight explicitly reviewed built-in references. Results use deterministic TSV fields `source,id,category,score,url,title`; no output file, shell, browser or dynamic provider selection is available.

## Algorithm-category evaluation (reference, not code borrowing)

| Category | Reference donor | Candidate algorithms | Selected implementation | Reason |
| --- | --- | --- | --- | --- |
| Directed dependency ordering | LeetCode 210 `course-schedule-ii`; GeeksforGeeks `topological-sorting-indegree-based-solution` | DFS/Kahn FIFO/Kahn heap | Existing `PlanOrder` min-heap Kahn | Lexical deterministic tie-break; already merged |
| Prefix search | HackerRank `contacts` | Linear scan/trie/sorted vocabulary | Sorted vocabulary + postings union | 4096-document bounded corpus, immutable index, minimal structural overhead |
| Exact multi-term lookup | LeetCode 208 `implement-trie-prefix-tree` (conceptual) | Linear scan/trie/inverted postings | Immutable sorted inverted postings | Efficient selective lookup, no mutable trie ownership |
| Posting intersection | Two-pointer / galloping / bitmap | Two-pointer | Java and JNI two-pointer | Bounded monotonic arrays, straightforward parity and refusal proofs |
| Bounded result ranking | LeetCode 703 `kth-largest-element-in-a-stream`; GeeksforGeeks `k-largestor-smallest-elements-in-an-array`; Lucene `PriorityQueue` | Full sort / bounded object heap / primitive heap | Bounded primitive worst-first heap | Preserve total rank while keeping only requested IDs/scores and materializing final hits |
| Streaming median | HackerRank `ctci-find-the-running-median` | Sorting/two heaps | Deferred | No streaming quantile requirement; avoid unrelated algorithm code |

## Admission / verification

1. Inventory base commit, file paths and Git object IDs. Document contract before code. Do not modify the browser extension, root manifest, existing Java/JNI API, or build plugin.
2. Add Java index and independent C++ JNI peer; `javac -Xlint:all -Werror` and native `g++ -std=c++17 -Wall -Wextra -Werror` must pass.
3. Run search oracle tests (source/category filters, prefix, ranking, deterministic permutation, refusal and immutability). Run JNI parity on boundary and exhaustive small posting sets with `-Xcheck:jni`.
4. Run existing `java-agent/scripts/verify.sh` unchanged, then the additive search suite. Compare all source SHA-256 and Git blob identities against the publication tree.
5. Publish a draft PR only after source/runtime verification; CI Maven and multi-OS qualification remain separately pending until GitHub checks are observed.

## Operator examples (run after `sh java-agent/scripts/verify-problem-search.sh`)

```sh
java -cp java-agent/target/classes io.synexia.chromeagent.ProblemSearchMain --category=graph 'topologi*'
java -cp java-agent/target/classes io.synexia.chromeagent.ProblemSearchMain --source=hackerrank --category=search prefix
java -cp java-agent/target/classes io.synexia.chromeagent.ProblemSearchMain --tsv=/approved/catalogue.tsv --limit=10 'binary search'
```

The last example requires a pre-existing, approved, immutable local TSV file with the documented header, source-specific canonical URLs and at most 4096 entries. This is explicitly not automatic site indexing. Caller-owned metadata licensing and update cadence remain outside the module. To select the separately compiled native posting bridge, an embedding Java caller loads `NativePostingIntersection.load(approvedAbsoluteLibrary)` and constructs `new ProblemSearchIndex(records, ProblemSearchIndex.Backend.JNI)`. The CLI defaults to Java; its explicit `--jni-lib` and `--jni-sha256` option pair is documented in [the pinned JNI CLI contract](M3_PINNED_JNI_CLI_V1.md).
