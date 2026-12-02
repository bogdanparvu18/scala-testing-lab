package lab

import java.nio.file.Path
import java.util.Locale

/** Two source layouts: a named adult dose in prose, and a product/strength table
  * with an explicit common interval, ingredient, dose unit and 24-hour ceiling.
  */
private[lab] object ProfessionalTabletDosage:
  private val recommendation = """(?i)(?:4\.2\s+)?Recommended Dose and Dosage Adjustment:?""".r
  private val adults = """(?i)(Adults(?: and children [1-9]\d? years(?: of age)? and (?:older|over))?):\s*(.*)""".r
  private val daily = """(?i)(?:Take )?(one|1) (?:([^,.:]{1,100}) )?(tablet|caplet)(?:, (\d+(?:\.\d+)?)\s*(mg|mcg|g),)? once daily\.""".r
  private val tableHead = (
    """(?is)(Mild to moderate pain or fever)\.\s+Adults:\s*Single oral dose may be taken every\s+([1-9]\d?)\s*(?:to|[-–—])\s*([1-9]\d?) """ +
    """hours, as (?:required|needed|necessary), not to exceed the maximum daily dose \((\d+) mg\) in 24 hours(?: unless directed by a physician)?\. """ +
    """Product Strength \(([^()]{1,100}?) mg/tablet\) Single Oral Dose Maximum Daily Dose \((\d+) mg\)"""
  ).r
  private val tablets = """(?:tablets?(?:\s+or\s+caplets?)?|caplets?)"""
  private val row = (s"(?is)^(.+?)\\s+(\\d+(?:\\.\\d+)?)\\s*(mg|mcg|g)\\s+([1-9]\\d?)(?:\\s+or\\s+([1-9]\\d?))?\\s+($tablets)\\s+([1-9]\\d?)\\s+($tablets)(?=\\s|$$)").r
  private def flat(text: String): String = text.trim.replaceAll("\\s+", " ")
  private def brandStem(name: String): String = name.toLowerCase(Locale.ROOT).stripSuffix(" tablets").stripSuffix(" caplets")
  private def mgText(value: BigDecimal): String = value.bigDecimal.stripTrailingZeros.toPlainString + " mg"

  /** Unnamed tablets are valid only inside an already identified patient's leaflet. */
  def simple(text: String, page: Int, brand: String, mg: BigDecimal, requireProduct: Boolean = false): Option[RegimenSuggestion] =
    text match
      case adults(population, daily(_, name, _, number, unit)) =>
        val named = Option(name).map(_.trim)
        Option.when(named.forall(_.equalsIgnoreCase(brand)) && (!requireProduct || (named.isDefined && number != null)) &&
          Option(number).forall(n => ProductStrength.parse(s"$n $unit").exists(_.massMg == mg))) {
          RegimenSuggestion(mgText(mg), "QD", page, s"$brand · $population", text,
            RegimenRule(1, mg, mg, 24, 24, false, Some(mg), None))
        }
      case _ => None

  def inspect(path: Path, selected: MonographTablet): Option[RegimenSuggestion] =
    val found = Vector.newBuilder[Option[RegimenSuggestion]]
    var current = Option.empty[(Int, Vector[String])]
    var ambiguous = false
    MonographDosage.readSection(path) { (page, raw) =>
      val lines = raw.map(s => flat(s.replace("®", "").replace("™", ""))).filter(s =>
        s.nonEmpty && !s.matches("(?i)^(?:.*? )?Page [0-9]+ of [0-9]+$"))
      val at = lines.indexWhere(recommendation.matches)
      if at >= 0 then
        current.foreach { (p, body) => found += parse(p, body, selected) }
        current = Some((page, lines.drop(at + 1)))
        if lines.count(recommendation.matches) > 1 then ambiguous = true
      else if lines.nonEmpty then current.foreach { (_, body) =>
        // Never attribute a dose row on another physical page to the heading page.
        if !body.exists(_.startsWith("Children:")) then ambiguous = true
      }
      true
    }
    current.foreach { (p, body) => found += parse(p, body, selected) }
    if ambiguous then None else found.result().distinct match
      case Vector(Some(suggestion)) => Some(suggestion)
      case _ => None

  private def parse(page: Int, body: Vector[String], selected: MonographTablet): Option[RegimenSuggestion] =
    simple(body.mkString(" "), page, selected.brand, selected.mg, requireProduct = true).orElse {
      val end = body.indexWhere(_.startsWith("Children:"))
      if end < 0 then None else table(page, body.take(end), selected)
    }

  private def table(page: Int, lines: Vector[String], selected: MonographTablet): Option[RegimenSuggestion] =
    val text = lines.mkString("\n")
    val singleLine = lines.mkString(" ")
    tableHead.findPrefixMatchOf(singleLine).flatMap { head =>
      val ingredient = head.group(5).toLowerCase(Locale.ROOT)
      val min = head.group(2).toInt
      val max = head.group(3).toInt
      val daily = BigDecimal(head.group(4))
      if !selected.names(ingredient) || min > max || max > 24 || daily != BigDecimal(head.group(6)) then None
      else
        // Replacing line breaks by single spaces preserves the header offset. Retain
        // row-label line boundaries so "ACME" cannot accidentally match "ACME PLUS".
        var remaining = text.drop(head.end).trim
        val matches = Vector.newBuilder[RegimenSuggestion]
        var valid = true
        while remaining.nonEmpty && valid do
          row.findPrefixMatchOf(remaining) match
            case None => valid = false
            case Some(r) =>
              val strength = ProductStrength.parse(s"${r.group(2)} ${r.group(3)}")
              val names = r.group(1).linesIterator.map(_.trim).toVector
              val units = flat(r.group(6)).toLowerCase(Locale.ROOT)
              val capUnits = flat(r.group(8)).toLowerCase(Locale.ROOT)
              val counts = (Vector(r.group(4).toInt) ++ Option(r.group(5)).map(_.toInt))
              val perDay = r.group(7).toInt
              if counts.last < counts.head || perDay < counts.last || strength.forall(_.massMg * perDay != daily) ||
                  units.replace("tablets", "tablet").replace("caplets", "caplet") != capUnits.replace("tablets", "tablet").replace("caplets", "caplet") then valid = false
              else if strength.exists(_.massMg == selected.mg) && names.exists(_.equalsIgnoreCase(selected.brand)) then
                // A damaged row must not be consumed as a neighbouring row's label.
                if !names.forall(n => brandStem(n) == brandStem(selected.brand)) then valid = false
                else
                  val doses = counts.map(_ * selected.mg)
                  val frequency = if min == max then s"q${min}h PRN" else s"q$min-${max}h PRN"
                  matches += RegimenSuggestion(mgText(doses.head), frequency, page, s"${selected.brand} · Adults · ${head.group(1)}",
                    s"${head.matched}. ${flat(r.matched)}", RegimenRule(1, doses.head, doses.last, min, max, true, Some(doses.last), Some(daily), Some(doses)))
              remaining = remaining.drop(r.end).trim
        if valid then matches.result() match
          case Vector(suggestion) => Some(suggestion)
          case _ => None
        else None
    }
