A Scaladoc wiki block, which Jekyll's lax parser prints as a lone brace:

```scala
/**
 * {{{
 *   sbt "samples/runMain org.example.Main"
 * }}}
 */
```

A template placeholder `{{name}}` is an undefined variable: Jekyll prints nothing.

An unparsable `{{...}}` prints nothing either, and `{{ "quoted" junk }}` prints its literal.
