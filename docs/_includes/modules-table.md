{% assign area = site.data.modules.areas | where: "name", include.area | first %}
| Artifact | Tier | What it is for | Depends on | Guide |
|---|---|---|---|---|
{% for m in area.modules %}| <a id="{{ m.artifact }}"></a>`{{ m.artifact }}`{% if m.usage == "test" %} (test){% elsif m.usage == "build-tool" %} (build tool){% elsif m.usage == "bom" %} (POM){% endif %}{% unless m.released %}<br>**Not yet released** (next release){% endunless %} | {{ m.tier }}{% if m.other_tiers.size > 0 %} (also {{ m.other_tiers | join: ", " }}){% endif %} | {{ m.purpose }} | {% for d in m.depends_on %}`{{ d }}`{% unless forloop.last %}, {% endunless %}{% endfor %}{% if m.optional.size > 0 %}{% if m.depends_on.size > 0 %}; {% endif %}optional: {% for d in m.optional %}`{{ d }}`{% unless forloop.last %}, {% endunless %}{% endfor %}{% endif %}{% if m.depends_on.size == 0 and m.optional.size == 0 %}-{% endif %} | [Guide]({{ m.guide }}) |
{% endfor %}
