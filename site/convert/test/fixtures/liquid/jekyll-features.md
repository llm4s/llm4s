Release {{ site.data.project.latest_release }}, {{ site.data.project.released | date: "%-d %B %Y" }}.

{% for m in site.data.project.modules %}{{ m.name }} ({{ m.tier }}){% unless forloop.last %}, {% endunless %}{% endfor %}

{% assign stable = site.data.project.modules | where: "tier", "Stable" %}Stable: {{ stable | map: "name" | join: ", " }}.

The client is {% include api.html t="org.llm4s.llmconnect.LLMClient" %} and {% include api.html t="org.llm4s.config.Llm4sConfig$" text="the loader" %}.

Links: {{ '/guide/' | relative_url }}, {{ 'guide/' | relative_url }}, {{ '/feed.xml' | absolute_url }}.

JSON: {{ site.data.project.modules | jsonify }}. Escaped: {{ "a < b & c" | xml_escape }}. When: {{ "2026-11-25 09:00:00 +0000" | date_to_xmlschema }}.

Posts: {% for post in site.posts %}{{ post.title }} at {{ post.url }} on {{ post.date | date: "%Y-%m-%d" }}{% endfor %}.

Page: {{ page.title }} at {{ page.url }}; site: {{ site.title }}, {{ site.discord_invite }}.

{% raw %}
Raw {{ kept.as.is }} and {% if %} too.
{% endraw %}
