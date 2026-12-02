package lab

import java.nio.file.Path

/** The adult pain/fever instruction in the Canadian ASPIRIN Extra Strength leaflet.
  * The combined PDF also contains unrelated products, cardiovascular indications and migraine dosing.
  */
private[lab] object AspirinPatientLeaflet:
  private val brand = "ASPIRIN Extra Strength"
  private val ingredient = "ACETYLSALICYLIC ACID 500 MG"
  private val leafletTitle = "PATIENT MEDICATION INFORMATION"
  private val identity = """(?i)acetylsalicylic acid \(ASA\) tablets, USP, 500\s*mg""".r
  private val howTo = s"How to take $brand:"
  private val pain = """(?i)Adults\s*(?:≥|>=)\s*18 years:\s*Dose for Pain And Fever:\s*(.*)""".r
  private val migraine = """(?i)Dose for Migraine and Associated Symptoms\s*\(light and sound sensitivity\):.*""".r
  private val instruction = (
    """(?i)([1-9]\d?) or ([1-9]\d?) tablets with a glass \(250\s*mL\) of milk or water """ +
    """every ([1-9]\d?) to ([1-9]\d?) hours as necessary, up to ([1-9]\d?) tablets daily\.?"""
  ).r

  def tabletStrengthMg(rxcui: String, product: CanadianProduct): Option[BigDecimal] =
    val eligible = rxcui == "198471" && product.din == "02150336" && product.drugCode == 19475 &&
      product.brandName.equalsIgnoreCase(brand) && product.ingredientNames == Vector("aspirin") &&
      product.ingredients == Vector(ingredient) && product.forms == Vector("TABLET") && product.routes == Vector("ORAL")
    product.strength.flatMap(ProductStrength.parse).filter(s => eligible && s.volumeMl.isEmpty && s.massMg == 500).map(_.massMg)

  def inspect(path: Path, tabletMg: BigDecimal): Option[RegimenSuggestion] =
    val matches = Vector.newBuilder[Option[RegimenSuggestion]]
    var inLeaflet = false
    MonographDosage.readPages(path) { (page, raw) =>
      val lines = raw.filter(_.nonEmpty).map(_.replace("®", "").replaceAll("\\s+", " "))
      val title = lines.indexWhere(_.equalsIgnoreCase(leafletTitle))
      if title >= 0 then
        // A new patient leaflet closes the previous product's scope.
        val header = lines.drop(title + 1).dropWhile(_.equalsIgnoreCase("READ THIS FOR SAFE AND EFFECTIVE USE OF YOUR MEDICINE"))
        inLeaflet = header.headOption.exists(_.equalsIgnoreCase(brand)) && header.lift(1).exists(identity.matches)
      if inLeaflet then
        val body = lines.drop(title + 1)
        val starts = body.indices.filter(i => body(i).equalsIgnoreCase(howTo))
        // An orphaned or repeated indication elsewhere on this page is ambiguous.
        if starts.size != body.count(pain.matches) then matches += None
        else starts.zip(starts.drop(1) :+ body.size).foreach { (start, end) =>
          matches += readDose(body.slice(start + 1, end), page, tabletMg)
        }
      true
    }
    // Identical copies on different pages share a rule. Competing or unrecognized
    // instructions within this product's own leaflet invalidate the suggestion.
    matches.result().distinctBy(_.map(s => (s.rule, s.evidence))) match
      case Vector(Some(suggestion)) => Some(suggestion)
      case _ => None

  private def readDose(lines: Vector[String], page: Int, tabletMg: BigDecimal): Option[RegimenSuggestion] =
    val usual = lines.indices.filter(i => lines(i).equalsIgnoreCase("Usual dose:"))
    if usual.size != 1 then return None
    val after = lines.drop(usual.head + 1)
    val boundary = after.indexWhere(migraine.matches)
    if boundary <= 0 || boundary > 5 then return None
    val evidence = after.take(boundary).mkString(" ")
    evidence match
      case pain(instruction(low, high, start, end, daily)) =>
        val first = tabletMg * low.toInt
        val last = tabletMg * high.toInt
        val ceiling = tabletMg * daily.toInt
        val from = start.toInt
        val until = end.toInt
        Option.when(first < last && ceiling >= last && from < until && until <= 24) {
          val rule = RegimenRule(1, first, last, from, until, true, Some(last), Some(ceiling), Some(Vector(first, last)))
          RegimenSuggestion(s"${first.bigDecimal.stripTrailingZeros.toPlainString} mg", s"q$from-${until}h PRN", page,
            s"$brand · Pain and fever in adults 18 years and older", evidence, rule)
        }
      case _ => None
