/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package policymcp

import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ToolsTest {

    @TempDir
    Path tmp

    Path savedCacheFile
    long savedTtl
    List<String> calls = []

    @BeforeEach
    void redirectCache() {
        savedCacheFile = Fetcher.CACHE_FILE
        savedTtl = Fetcher.CACHE_TTL
        Fetcher.CACHE_FILE = tmp.resolve('policy_cache.json')
        Fetcher.CACHE_TTL = 30L * 24L * 3600L
    }

    @AfterEach
    void restoreCache() {
        Fetcher.CACHE_FILE = savedCacheFile
        Fetcher.CACHE_TTL = savedTtl
        Fetcher.metaClass = null
    }

    private void seedCache(Map<String, String> entries, double age = 0.0d) {
        Map cache = [:]
        double now = System.currentTimeMillis() / 1000d - age
        entries.each { key, text ->
            cache[key] = [text: text, fetched_at: now, url: Sources.POLICY_SOURCES[key].url]
        }
        Fetcher.saveCache(cache)
    }

    private void patchFetch(Map<String, String> responses) {
        calls = []
        Fetcher.metaClass.static.fetchPage = { String url ->
            calls << url
            [responses.get(url, "[stub: no response for ${url}]".toString()), []]
        }
    }

    // ------------------------------------------------------------------
    // html_to_text
    // ------------------------------------------------------------------

    @Test
    void 'htmlToTextWithAnchors extracts body text'() {
        def (text, _) = Fetcher.htmlToTextWithAnchors('<p>Hello <strong>world</strong></p>')
        assert text.contains('Hello')
        assert text.contains('world')
    }

    @Test
    void 'htmlToTextWithAnchors strips nav and script'() {
        String html = '<nav>Skip</nav><script>alert(1)</script><main><p>Content</p></main>'
        assert Fetcher.htmlToTextWithAnchors(html)[0] == 'Content'
    }

    @Test
    void 'htmlToTextWithAnchors collapses blank lines'() {
        def (text, _) = Fetcher.htmlToTextWithAnchors('<p>A</p>\n\n\n\n\n<p>B</p>')
        assert !text.contains('\n\n\n')
    }

    @Test
    void 'htmlToTextWithAnchors decodes entities'() {
        def (text, _) = Fetcher.htmlToTextWithAnchors('<p>A &amp; B</p>')
        assert !text.contains('&amp;')
        assert text.contains('A & B')
    }

    // ------------------------------------------------------------------
    // cache load / save
    // ------------------------------------------------------------------

    @Test
    void 'loadCache returns empty map when file missing'() {
        assert Fetcher.loadCache() == [:]
    }

    @Test
    void 'loadCache returns empty map on corrupt JSON'() {
        Fetcher.CACHE_FILE.text = '{bad json'
        assert Fetcher.loadCache() == [:]
    }

    @Test
    void 'saveAndLoadCache round-trip'() {
        def cache = [release_policy: [text: 'hello', fetched_at: 1.0, url: 'https://example.com']]
        Fetcher.saveCache(cache)
        assert Fetcher.loadCache() == cache
    }

    @Test
    void 'saveCache writes atomically and never produces empty or partial files'() {
        // simulate concurrent writers; without atomic rename, a reader interleaving
        // the writers can observe a half-written empty/truncated file.
        int writers = 8, iterations = 25
        def pool = Executors.newVirtualThreadPerTaskExecutor()
        def stop = new AtomicBoolean()
        def corruptionDetected = new AtomicReference<String>()
        try {
            def writeFutures = (1..writers).collect { id ->
                pool.submit {
                    iterations.times { i ->
                        Fetcher.saveCache([(id.toString()): [text: 'x' * 5000, fetched_at: i as double]])
                    }
                }
            }
            def reader = pool.submit {
                while (!stop.get()) {
                    if (Fetcher.CACHE_FILE) {
                        try {
                            new JsonSlurper().parse(Fetcher.CACHE_FILE)
                        } catch (Exception ex) {
                            corruptionDetected.compareAndSet(null, ex.message)
                            return
                        }
                    }
                }
            }
            writeFutures*.get()
            stop.set(true)
            reader.get()
        } finally {
            pool.shutdown()
        }
        assert corruptionDetected.get() == null : "concurrent reader saw corrupt JSON: ${corruptionDetected.get()}"
    }

    @Test
    void 'TTL boundary: exactly at TTL still treated as stale'() {
        String url = Sources.POLICY_SOURCES.voting.url
        patchFetch((url): 'Fresh after expiry')
        // age == TTL should refetch (strict less-than in get_policy_text)
        seedCache([voting: 'Old'], Fetcher.CACHE_TTL as double)
        def cache = Fetcher.loadCache()
        assert Fetcher.getPolicyText('voting', cache) == 'Fresh after expiry'
        assert calls == [url]
    }

    @Test
    void 'TTL: timestamps survive JSON round-trip and are honoured'() {
        // BigDecimal/Long coercion through JsonSlurper used to be a footgun
        Fetcher.saveCache(release_policy: [text: 'cached', fetched_at: 1700_000_000.5d, url: 'x'])
        def reloaded = Fetcher.loadCache()
        assert reloaded.release_policy.fetched_at instanceof Number
        assert ((reloaded.release_policy.fetched_at as double) - 1700_000_000.5d).abs() < 0.001d
    }

    // ------------------------------------------------------------------
    // get_policy_text — cache hit / miss / TTL / force
    // ------------------------------------------------------------------

    @Test
    void 'getPolicyText returns cached value without fetching'() {
        patchFetch([:])
        seedCache(release_policy: 'Cached content')
        def cache = Fetcher.loadCache()
        String result = Fetcher.getPolicyText('release_policy', cache)
        assert result == 'Cached content'
        assert calls == []
    }

    @Test
    void 'getPolicyText fetches when cache empty'() {
        String url = Sources.POLICY_SOURCES.release_policy.url
        patchFetch((url): 'Fresh content')
        Map cache = [:]
        String result = Fetcher.getPolicyText('release_policy', cache)
        assert result == 'Fresh content'
        assert calls == [url]
        assert cache.release_policy.text == 'Fresh content'
    }

    @Test
    void 'getPolicyText fetches when entry stale'() {
        String url = Sources.POLICY_SOURCES.branding.url
        patchFetch((url): 'Refreshed')
        seedCache([branding: 'Old'], 31L * 24L * 3600L)
        def cache = Fetcher.loadCache()
        assert Fetcher.getPolicyText('branding', cache) == 'Refreshed'
    }

    @Test
    void 'getPolicyText force bypasses fresh cache'() {
        String url = Sources.POLICY_SOURCES.voting.url
        patchFetch((url): 'Force-refreshed')
        seedCache(voting: 'Still fresh')
        def cache = Fetcher.loadCache()
        assert Fetcher.getPolicyText('voting', cache, true) == 'Force-refreshed'
    }

    @Test
    void 'getPolicyText does not cache fetch errors'() {
        String url = Sources.POLICY_SOURCES.security.url
        patchFetch((url): '[Error fetching ' + url + ': simulated]')
        Map cache = [:]
        String result = Fetcher.getPolicyText('security', cache)
        assert result.startsWith('[Error')
        assert !cache.containsKey('security'), 'fetch errors must not poison the cache'
        assert Fetcher.loadCache() == [:], 'fetch errors must not be persisted'
    }

    // ------------------------------------------------------------------
    // tools.listPolicies
    // ------------------------------------------------------------------

    @Test
    void 'listPolicies includes all keys'() {
        String result = Tools.listPolicies()
        assert Sources.POLICY_SOURCES.keySet().every { key ->
            result.contains(key)
        }
    }

    @Test
    void 'listPolicies shows cache age for cached entries'() {
        seedCache([release_policy: 'x'], 7200d)
        assert Tools.listPolicies().contains('cached')
    }

    @Test
    void 'listPolicies shows not fetched for empty cache'() {
        assert Tools.listPolicies().contains('not yet fetched')
    }

    // ------------------------------------------------------------------
    // tools.getPolicy
    // ------------------------------------------------------------------

    @Test
    void 'getPolicy returns cached content'() {
        patchFetch([:])
        seedCache(incubator: 'Incubator policy text')
        String result = Tools.getPolicy('incubator')
        assert result.contains('Incubator policy text')
        assert result.contains(Sources.POLICY_SOURCES.incubator.url)
    }

    @Test
    void 'getPolicy returns error for unknown key'() {
        String result = Tools.getPolicy('nonexistent_key')
        assert result.contains('Unknown policy key')
        assert result.contains('nonexistent_key')
    }

    @Test
    void 'getPolicy includes section and source'() {
        patchFetch([:])
        seedCache(branding: 'Branding rules')
        String result = Tools.getPolicy('branding')
        assert result.contains('Branding')
        assert result.contains('Source:')
    }

    @Test
    void 'getPolicy force refresh re-fetches'() {
        String url = Sources.POLICY_SOURCES.release_policy.url
        patchFetch((url): 'Updated text')
        seedCache(release_policy: 'Old text')
        String result = Tools.getPolicy('release_policy', true)
        assert result.contains('Updated text')
        assert calls == [url]
    }

    // ------------------------------------------------------------------
    // tools.searchPolicies
    // ------------------------------------------------------------------

    @Test
    void 'searchPolicies finds matching text'() {
        seedCache(release_policy: 'A release must be voted on by the PMC.')
        String result = Tools.searchPolicies('voted PMC')
        assert result.contains('release_policy')
        assert result.contains('voted')
    }

    @Test
    void 'searchPolicies returns no results message'() {
        seedCache(release_policy: 'unrelated text')
        String result = Tools.searchPolicies('xyzzy_not_found_anywhere')
        assert result.contains('No results')
    }

    @Test
    void 'searchPolicies fetches uncached policies'() {
        seedCache(voting: 'voting rules here')
        Map<String, String> responses = Sources.POLICY_SOURCES.collectEntries { k, v ->
            [(v.url): 'xyzzy unique content']
        }
        patchFetch(responses)
        String result = Tools.searchPolicies('xyzzy unique content')
        assert !result.contains('No results')
        assert !result.contains('uncached')
    }

    @Test
    void 'searchPolicies empty query returns prompt'() {
        assert Tools.searchPolicies('   ').toLowerCase().contains('provide a search query')
    }

    @Test
    void 'searchPolicies deduplicates nearby lines'() {
        seedCache(voting: (['vote vote vote'] * 20).join('\n'))
        String result = Tools.searchPolicies('vote', 5)
        assert result.count('```') <= 12 : 'expected at most 5 result blocks (10 fences) plus header buffer'
    }

    @Test
    void 'searchPolicies respects max results'() {
        Map seed = Sources.POLICY_SOURCES.collectEntries { k, _ -> [(k): 'license text here'] }
        seedCache(seed)
        String result = Tools.searchPolicies('license', 3)
        assert result.count('```') == 6
    }

    // ------------------------------------------------------------------
    // tools.refreshCache
    // ------------------------------------------------------------------

    @Test
    void 'refreshCache updates stored content'() {
        patchFetch((Sources.POLICY_SOURCES.security.url): 'Updated security guidance')
        String result = Tools.refreshCache(['security'])
        assert result.contains('security')
        assert Fetcher.loadCache().security.text == 'Updated security guidance'
    }

    @Test
    void 'refreshCache reports unknown key'() {
        patchFetch([:])
        String result = Tools.refreshCache(['does_not_exist'])
        assert result.contains('Unknown key')
        assert result.contains('does_not_exist')
    }

    @Test
    void 'refreshCache all when keys is null'() {
        Map<String, String> responses = Sources.POLICY_SOURCES.collectEntries { k, v ->
            [(v.url): 'ok']
        }
        patchFetch(responses)
        String result = Tools.refreshCache()
        assert result.contains("Refreshed ${Sources.POLICY_SOURCES.size()} policies")
        assert Fetcher.loadCache().size() == Sources.POLICY_SOURCES.size()
    }
}
