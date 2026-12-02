package lab

import java.nio.file.Path
import MonographTablet.clean

/** Bounded English patient-leaflet layouts for single-ingredient oral tablets. Both
  * the product caption and the ingredient/form/strength line must identify the
  * selected Canadian presentation. Other leaflets in the same PDF are independent.
  */
private[lab] object CanadianPatientLeaflet:
  private val sectionTitle = """(?i)(?:PATIENT MEDICATION INFORMATION|PART III:\s*CONSUMER INFORMATION)""".r
  private val adultPain = """(?i)Adults\s*(?:≥|>=)\s*([1-9]\d?) years:\s*Dose for Pain And Fever:\s*(.*)""".r
  private val adultsAndChildren = """(?i)(Adults and children [1-9]\d? years and (?:over|older)):\s*(.*)""".r
  private val boundary = """(?i)(?:Dose for [^:]{1,120}:.*|Overdose:)""".r
  private val sharedInterval = (
    """(?i)([1-9]\d?) or ([1-9]\d?) (tablets|caplets)(?: with a glass \(\d+\s*mL\) of milk or water)? """ +
    """every ([1-9]\d?) to ([1-9]\d?) hours as (?:necessary|needed|required), up to ([1-9]\d?) (tablets|caplets) daily\.?"""
  ).r
  private val pairedIntervals = (
    """(?i)Take ([1-9]\d?) \(every ([1-9]\d?) hours?\) or ([1-9]\d?) \(every ([1-9]\d?) to ([1-9]\d?) hours?\) """ +
    """(tablets|caplets) as (?:needed|required|necessary)\. Do not exceed ([1-9]\d?) (tablets|caplets) in 24 hours""" +
    """(?:, unless directed by a physician)?\. Do not use longer than [1-9]\d? days for a fever or [1-9]\d? days for pain relief\.""" +
    """(?: Children under [1-9]\d? should use Children['’]s [\p{L}\d -]{1,55}\.?)?"""
  ).r

  def inspect(path: Path, selected: MonographTablet): Option[RegimenSuggestion] =
    val matches = Vector.newBuilder[Option[RegimenSuggestion]]
    var title = Option.empty[String]
    MonographDosage.readPages(path) { (page, raw) =>
      val lines = raw.map(clean).filter(_.nonEmpty)
      // Split at each leaflet heading, even when two leaflets share a physical page.
      val headings = lines.indices.filter(i => sectionTitle.matches(lines(i)))
      val starts = if headings.headOption.contains(0) then headings else 0 +: headings
      starts.zip(starts.drop(1) :+ lines.size).foreach { (start, end) =>
        val section = lines.slice(start, end)
        val body = if section.headOption.exists(sectionTitle.matches) then
          val header = section.drop(1).dropWhile(_.equalsIgnoreCase("READ THIS FOR SAFE AND EFFECTIVE USE OF YOUR MEDICINE"))
          title = header.headOption.filter(_.equalsIgnoreCase(selected.brand)).filter(_ => header.lift(1).exists(selected.matchesLabel))
          header.drop(2)
        else section
        title.foreach { brand =>
          val starts = body.indices.filter(i =>
            body(i).equalsIgnoreCase(s"How to take $brand:") || body(i).equalsIgnoreCase("PROPER USE OF THIS MEDICATION"))
          // Count unrecognized and additional blocks as well as successful matches.
          if starts.size != body.count(_.equalsIgnoreCase("Usual dose:")) ||
              (starts.isEmpty && body.exists(adultPain.matches)) then matches += None
          else starts.zip(starts.drop(1) :+ body.size).foreach { (start, end) =>
            matches += readDose(body.slice(start + 1, end), page, brand, selected.mg)
          }
        }
      }
      true
    }
    matches.result().distinctBy(_.map(s => (s.context, s.rule, s.evidence))) match
      case Vector(Some(suggestion)) => Some(suggestion)
      case _ => None

  private def readDose(lines: Vector[String], page: Int, brand: String, tabletMg: BigDecimal): Option[RegimenSuggestion] =
    val usual = lines.indexWhere(_.equalsIgnoreCase("Usual dose:"))
    if usual < 0 then return None
    val after = lines.drop(usual + 1)
    val end = after.indexWhere(boundary.matches)
    if end <= 0 || end > 9 then return None
    val nextHeading = after(end).takeWhile(_ != ':')
    if nextHeading.matches("(?i)Dose for .*\\b(?:pain|fever)\\b.*") || after.drop(end + 1).exists(adultPain.matches) then return None
    val evidence = after.take(end).mkString(" ")
    if after(end).equalsIgnoreCase("Overdose:") then
      ProfessionalTabletDosage.simple(evidence, page, brand, tabletMg) match
        case Some(draft) => return Some(draft)
        case None => ()
    val parsed = evidence match
      case adultPain(age, sharedInterval(low, high, form, start, end, max, capForm)) if age.toInt >= 18 && form.equalsIgnoreCase(capForm) =>
        val intervals = Vector(DoseInterval(tabletMg * low.toInt, start.toInt, end.toInt),
          DoseInterval(tabletMg * high.toInt, start.toInt, end.toInt))
        Some((s"Pain and fever in adults $age years and older", intervals, tabletMg * max.toInt))
      case adultsAndChildren(population, pairedIntervals(low, first, high, from, until, form, max, capForm)) if form.equalsIgnoreCase(capForm) =>
        val intervals = Vector(DoseInterval(tabletMg * low.toInt, first.toInt, first.toInt),
          DoseInterval(tabletMg * high.toInt, from.toInt, until.toInt))
        Some((s"Pain and fever · $population", intervals, tabletMg * max.toInt))
      case _ => None
    parsed.flatMap { (population, intervals, ceiling) =>
      val primary = intervals.head
      val largest = intervals.last
      val paired = intervals.map(i => (i.minHours, i.maxHours)).distinct.size > 1
      Option.when(primary.doseMg < largest.doseMg && ceiling >= largest.doseMg &&
        intervals.forall(i => i.minHours <= i.maxHours && i.maxHours <= 24)) {
        val rule = RegimenRule(1, primary.doseMg, largest.doseMg, intervals.map(_.minHours).min, intervals.map(_.maxHours).max,
          true, Some(largest.doseMg), Some(ceiling), Some(intervals.map(_.doseMg)), Option.when(paired)(intervals))
        val hours = if primary.minHours == primary.maxHours then primary.minHours.toString else s"${primary.minHours}-${primary.maxHours}"
        RegimenSuggestion(s"${primary.doseMg.bigDecimal.stripTrailingZeros.toPlainString} mg", s"q${hours}h PRN", page,
          s"$brand · $population", evidence, rule)
      }
    }
