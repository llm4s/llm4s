import com.github.sbt.sbom.BomSbtPlugin
import com.github.sbt.sbom.BomSbtPlugin.autoImport.makeBom
import sbt._
import sbt.Keys._

/**
 * sbt 2 (#3191): a project's own `target` directory is no longer created (outputs go to the root's
 * `target/out`), and sbt-sbom 0.7.0's `makeBom` writes `<base>/target/<artifact>.bom.json` without creating the directory,
 * so `publishLocal` failed with NoSuchFileException. Create `<base>/target` first.
 */
object SbomTarget extends AutoPlugin {
  override def requires = BomSbtPlugin
  override def trigger  = allRequirements

  override lazy val projectSettings: Seq[Def.Setting[?]] = Seq(
    makeBom := Def.uncached(makeBom.dependsOn(Def.task(IO.createDirectory(baseDirectory.value / "target"))).value)
  )
}
