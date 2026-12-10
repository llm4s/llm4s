# Regenerates kramdown-headings.ids: the heading ids kramdown 2.5 with kramdown-parser-gfm 1.1 (the Jekyll site's
# Markdown: `input: GFM`) gives each heading of kramdown-headings.md, one per line.
#
#   ruby site/plugins/fixtures/kramdown-ids.rb > site/plugins/fixtures/kramdown-headings.ids
require 'kramdown'
require 'kramdown-parser-gfm'
text = File.read(File.join(__dir__, 'kramdown-headings.md'), encoding: 'utf-8')
html = Kramdown::Document.new(text, input: 'GFM', hard_wrap: false).to_html
puts html.scan(/<h[1-6] id="([^"]*)"/).map(&:first)
