package lab

import java.util.Locale

/** A single whole oral tablet with equivalent Canadian ingredient and presentation strengths. */
private[lab] final case class MonographTablet(brand: String, names: Set[String], mg: BigDecimal):
  def matchesLabel(line: String): Boolean = line match
    case MonographTablet.label(name, number, unit) =>
      names(name.toLowerCase(Locale.ROOT)) && ProductStrength.parse(s"$number $unit").exists(_.massMg == mg)
    case _ => false

private[lab] object MonographTablet:
  private val amount = """([0-9]+(?:\.[0-9]+)?)\s*(mcg|mg|g)"""
  private val ingredient = (s"(?i)^(.+?) $amount$$").r
  private val label = (s"(?i)^(.+?)(?: \\([A-Z0-9 -]{2,12}\\))? (?:tablets?|caplets?),? (?:USP,? )?$amount$$").r
  private val tabletForms = Set("TABLET", "TABLET (IMMEDIATE-RELEASE)")
  private def key(value: String): String = value.toLowerCase(Locale.ROOT)
  def clean(value: String): String = value.replace("®", "").replace("™", "").replaceAll("\\s+", " ").trim
  def from(product: CanadianProduct): Option[MonographTablet] =
    for
      case Vector(ingredient(name, number, unit)) <- Some(product.ingredients)
      case Vector(canonical) <- Some(product.ingredientNames)
      if canonical.nonEmpty && product.brandName.trim.nonEmpty && product.forms.size == 1 &&
        tabletForms(product.forms.head) && product.routes == Vector("ORAL")
      row <- ProductStrength.parse(s"$number $unit")
      strength <- product.strength.flatMap(ProductStrength.parse) if strength.equivalent(row)
    yield MonographTablet(clean(product.brandName), Set(key(name), key(canonical)), strength.massMg)
