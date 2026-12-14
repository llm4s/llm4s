{%- comment -%}
  The sample catalogue of docs/examples/index.md, from docs/_data/samples.yml (`sbt generateSamplesCatalogue`, #3778).
  `part="index"` renders the table of categories; with no part, every category's heading and its samples, after a
  filter box. The list works without JavaScript: the script only shows the filter box and hides what does not match.
{%- endcomment -%}
{%- if include.part == "index" -%}
| Category | Samples |
|---|---|
{% for c in site.data.samples.categories %}| [{{ c.name }}](#{{ c.anchor }}) | {{ c.samples | size }} |
{% endfor %}
{%- else -%}
<div id="llm4s-sample-filter" class="llm4s-sample-filter" hidden>
<label for="llm4s-sample-filter-text">{%- assign total = 0 -%}{%- for c in site.data.samples.categories -%}{%- assign total = total | plus: c.samples.size -%}{%- endfor %}Filter the {{ total }} samples by name, topic or module</label>
<input type="search" id="llm4s-sample-filter-text" placeholder="for example agent, rag or llm4s-zio" autocomplete="off">
<label for="llm4s-sample-filter-needs">Needs</label>
<select id="llm4s-sample-filter-needs">
<option value="">anything</option>
<option value="none">nothing: runs offline</option>
<option value="provider">a model provider</option>
<option value="local-model">a local model</option>
<option value="api-key">an API key or cloud credentials</option>
<option value="service">a service or tool</option>
</select>
<p id="llm4s-sample-filter-status" role="status" aria-live="polite"></p>
</div>
{% for c in site.data.samples.categories %}
{% if c.aliases.size > 0 %}{% for a in c.aliases %}<a id="{{ a }}"></a>{% endfor %}

{% endif %}### {{ c.name }} {#{{ c.anchor }}}
{: .no_toc }

{% for s in c.samples %}- <a id="{{ s.anchor }}" class="llm4s-sample" data-needs="{{ s.needs }}"></a>**[`{{ s.name }}`](https://github.com/llm4s/llm4s/blob/main/{{ s.source }})**: {{ s.description }}<br>
  **Needs:** {% case s.needs %}{% when "none" %}nothing{% if s.needs_detail != "" %}: {{ s.needs_detail }}{% else %}: no API key, no server{% endif %}{% when "provider" %}a model provider: {% if s.needs_detail != "" %}{{ s.needs_detail }}{% else %}the samples' `ollama-local` section, or [the one you select](#choosing-a-provider){% endif %}{% when "local-model" %}a local model: {{ s.needs_detail }}{% when "api-key" %}an API key or cloud credentials: {{ s.needs_detail }}{% when "service" %}a service or tool: {{ s.needs_detail }}{% endcase %}<br>
  **Modules:** {% for m in s.modules %}[`{{ m }}`](../reference/modules#{{ m }}){% unless forloop.last %}, {% endunless %}{% endfor %}<br>
  `{{ s.run }}`
{% endfor %}
{% endfor %}
<script>
  // The filter box: shown only when this script runs, so the list above is complete without JavaScript.
  (function () {
    var box = document.getElementById("llm4s-sample-filter");
    if (!box || !box.closest) { return; }
    var text = document.getElementById("llm4s-sample-filter-text");
    var needs = document.getElementById("llm4s-sample-filter-needs");
    var status = document.getElementById("llm4s-sample-filter-status");
    var items = Array.prototype.map.call(document.querySelectorAll("a.llm4s-sample"), function (a) {
      var li = a.closest("li");
      return { li: li, needs: a.getAttribute("data-needs"), text: li.textContent.toLowerCase() };
    });
    var lists = [];
    items.forEach(function (it) {
      if (lists.indexOf(it.li.parentElement) === -1) { lists.push(it.li.parentElement); }
    });
    // A category's heading: the nearest element before its list that is, or holds, a heading.
    function headingOf(list) {
      var el = list.previousElementSibling;
      while (el && !/^H[1-6]$/.test(el.tagName) && !el.querySelector("h1, h2, h3, h4, h5, h6")) {
        el = el.previousElementSibling;
      }
      return el;
    }
    var headings = lists.map(headingOf);
    function apply() {
      var words = text.value.toLowerCase().split(/\s+/).filter(Boolean);
      var kind = needs.value;
      var shown = 0;
      items.forEach(function (it) {
        var match = (kind === "" || it.needs === kind) && words.every(function (w) { return it.text.indexOf(w) !== -1; });
        it.li.hidden = !match;
        if (match) { shown += 1; }
      });
      lists.forEach(function (list, i) {
        var any = Array.prototype.some.call(list.children, function (li) { return !li.hidden; });
        list.hidden = !any;
        if (headings[i]) { headings[i].hidden = !any; }
      });
      status.textContent = (words.length || kind) ? shown + " of " + items.length + " samples match." : "";
    }
    text.addEventListener("input", apply);
    needs.addEventListener("change", apply);
    box.hidden = false;
  })();
</script>
{%- endif -%}
