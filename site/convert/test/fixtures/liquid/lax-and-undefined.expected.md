A Scaladoc wiki block, which Jekyll's lax parser prints as a lone brace:

```scala
/**
 * }
 */
```

A template placeholder `` is an undefined variable: Jekyll prints nothing.

An unparsable `` prints nothing either, and `quoted` prints its literal.
<!-- warnings:
invalid Liquid output {{{ * sbt "samples/runMain org.exampl... rendered as Jekyll's lax parser does, as "": wrap it in a raw block
invalid Liquid output {{...}} rendered as Jekyll's lax parser does, as "": wrap it in a raw block
undefined Liquid variable, rendered empty as Jekyll does: undefined variable: name, line:9, col:27
-->
