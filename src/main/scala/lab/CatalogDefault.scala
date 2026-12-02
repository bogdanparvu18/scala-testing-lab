package lab

import zio.*
import zio.json.*

final case class CatalogDefaultItem(rxcui: String, din: String, display: String, ingredientNames: Vector[String],
    routes: Vector[String], strength: Option[String], brandName: String) derives JsonCodec

final case class CatalogDefaultResult(release: String, query: String, status: String, reason: String,
    item: Option[CatalogDefaultItem] = None, regimenVerified: Boolean = false,
    @jsonExclude equivalents: Vector[CanadianProduct] = Vector.empty) derives JsonCodec

object CatalogDefaultResult:
  def noMatch(q: ProductSearchQuery): CatalogDefaultResult =
    CatalogDefaultResult(q.release, q.query, "not-found", "No matching ingredient or brand was found in this release.")
  def ambiguous(q: ProductSearchQuery): CatalogDefaultResult =
    CatalogDefaultResult(q.release, q.query, "ambiguous", "More than one ingredient, brand or formulation matches. Enter a more specific name.")
  def unsupported(q: ProductSearchQuery): CatalogDefaultResult =
    val reason = if q.strength.nonEmpty then "No supported Canadian presentation matching the specified product strength could be verified."
      else "No single supported Canadian presentation could be verified for this search."
    CatalogDefaultResult(q.release, q.query, "unsupported", reason)

object CatalogDefault:
  private val plainForms = Set("TABLET", "TABLET (IMMEDIATE-RELEASE)")
  private val ageSpecific = """(?i)\b(children\w*|child\w*|infants?|bab(y|ies)|juniors?|jr|p[aé]ediatr\w*|pediatr\w*|enfants?|nourrissons?|b[ée]b[ée]s?|youth)\b""".r

  /** Rank only presentations already verified against the complete RxNorm family and Canadian catalog. */
  def select(q: ProductSearchQuery, family: RxConcept, products: Vector[CanadianProductCandidates]): CatalogDefaultResult =
    import CatalogDefaultResult.*
    if products.exists(_.release != q.release) then return unsupported(q)
    val matched = products.flatMap(product => product.items.map(item => product -> item)).filter { (_, item) =>
      item.ingredientNames.nonEmpty && item.routes.size == 1 && item.forms.nonEmpty &&
        (family.tty == "BN" || (family.tty == "IN" &&
          item.ingredientNames.map(TextKey.normalize) == Vector(TextKey.normalize(family.display))))
    }
    if matched.isEmpty then return unsupported(q)
    if matched.map(_._2.ingredientNames.map(TextKey.normalize).sorted).distinct.size != 1 then return ambiguous(q)
    // A general ingredient/brand cannot select an age-specific presentation by label.
    // An explicitly age-qualified brand can still resolve its own unique formulation.
    val applicable = matched.filter { (_, item) =>
      val requestedStrength = q.strength.forall(wanted => item.strength.flatMap(ProductStrength.parse).exists(_.equivalent(wanted)))
      requestedStrength && (ageSpecific.findFirstIn(item.brandName).isEmpty ||
        (family.tty == "BN" && ageSpecific.findFirstIn(family.display).nonEmpty))
    }
    if applicable.isEmpty then return unsupported(q)
    val plain = applicable.flatMap { (product, item) =>
      Option.when(item.ingredientNames.size == 1 && item.routes == Vector("ORAL") && item.forms.forall(plainForms))(item)
        .flatMap(i => i.strength.flatMap(ProductStrength.parse).filter(_.volumeMl.isEmpty).map(s => (product, i) -> s.massMg))
    }
    val (choices, rationale) =
      if q.strength.nonEmpty then
        (if plain.nonEmpty then plain.map(_._1) else applicable, "Verified Canadian presentation matching the document's product strength")
      else if plain.nonEmpty then
        val lowest = plain.map(_._2).min
        (plain.collect { case (item, mass) if mass == lowest => item },
          "Lowest verified marketed strength among plain single-ingredient oral tablets")
      else (applicable, "Only verified RxNorm formulation for this ingredient or brand")
    if choices.map(_._1.rxcui).distinct.size != 1 then return ambiguous(q)
    val ordered = choices.map(_._2).distinct.sortBy { item =>
      val name = TextKey.normalize(item.brandName)
      (name != TextKey.normalize(family.display), name, item.din)
    }
    if ordered.map(_.din).distinct.size != ordered.size then return ambiguous(q)
    val rx = choices.head._1
    val selected = item(rx.rxcui, rx.rxnormDisplay, ordered.head)
    val tie = if ordered.size <= 1 then "" else ". Equivalent DINs are ordered by matching marketed name, name and DIN"
    CatalogDefaultResult(q.release, q.query, "selected", rationale + tie + ".", Some(selected), equivalents = ordered)

  private[lab] def item(rxcui: String, display: String, source: CanadianProduct): CatalogDefaultItem =
    CatalogDefaultItem(rxcui, source.din, display, source.ingredientNames, source.routes, source.strength, source.brandName)

  /** A preview reads only the local cache. An explicit confirmation is pinned to the RxCUI
    * returned by discovery and may fetch a bounded number of equivalent presentations.
    */
  private[lab] def withRegimen(result: CatalogDefaultResult, confirmed: Option[String])(
      assess: (String, CanadianProduct, Boolean) => Task[Option[Boolean]]): Task[CatalogDefaultResult] =
    if confirmed.exists(id => !result.item.exists(_.rxcui == id)) then
      ZIO.fail(ProductSearchFailure(409, "DEFAULT_PRODUCT_CHANGED", "The verified product changed. Search again."))
    else result.item match
      case None => ZIO.succeed(result)
      case Some(selected) =>
        def verified(p: CanadianProduct) = result.copy(
          item = Some(item(selected.rxcui, selected.display, p)), regimenVerified = true,
          reason = result.reason + " A matching instruction was verified in this DIN's monograph.")
        def cold(remaining: List[CanadianProduct]): Task[CatalogDefaultResult] = remaining match
          case Nil => ZIO.succeed(result.copy(reason = result.reason +
            " No supported dose and frequency were verified within the four-presentation download limit."))
          case p :: tail => assess(selected.rxcui, p, true).flatMap {
            case Some(true) => ZIO.succeed(verified(p))
            case _ => cold(tail)
          }
        def warm(remaining: List[CanadianProduct], missing: Vector[CanadianProduct]): Task[CatalogDefaultResult] = remaining match
          case Nil if confirmed.nonEmpty => cold(missing.toList)
          case Nil => ZIO.succeed(result.copy(reason = result.reason + " No applicable regimen is currently cached."))
          case p :: tail => assess(selected.rxcui, p, false).flatMap {
            case Some(true) => ZIO.succeed(verified(p))
            case None if missing.size < 4 => warm(tail, missing :+ p)
            case _ => warm(tail, missing)
          }
        warm(result.equivalents.toList, Vector.empty)
