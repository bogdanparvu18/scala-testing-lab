package lab

import java.nio.file.{Files, Path}
import org.apache.pdfbox.pdmodel.{PDDocument, PDPage, PDPageContentStream}
import org.apache.pdfbox.pdmodel.font.{PDType1Font, Standard14Fonts}
import scala.util.Using
import zio.*
import zio.test.*

object MonographDosageSpec extends ZIOSpecDefault:
  private def read[A](pages: Seq[String])(f: Path => A): Task[A] = ZIO.attemptBlocking {
    val path = Files.createTempFile("monograph-heading-", ".pdf")
    try
      Using.resource(new PDDocument()) { doc =>
        val font = new PDType1Font(Standard14Fonts.FontName.HELVETICA)
        pages.foreach { text =>
          val page = new PDPage()
          doc.addPage(page)
          if text.nonEmpty then Using.resource(new PDPageContentStream(doc, page)) { stream =>
            stream.beginText()
            stream.setFont(font, 12)
            stream.setLeading(16)
            stream.newLineAtOffset(40, 640)
            text.linesIterator.foreach { line =>
              stream.showText(line)
              stream.newLine()
            }
            stream.endText()
          }
        }
        doc.save(path.toFile)
      }
      f(path)
    finally Files.deleteIfExists(path)
  }

  private def locate(pages: String*): Task[Option[Int]] = read(pages)(MonographDosage.page)

  private val product = CanadianProduct("00000001", 1, "Example", Vector("EXAMPLE 20 MG"), Vector("TABLET"), Vector("ORAL"))
  private val group = "4 DOSAGE AND ADMINISTRATION\nImmediate Release:\nAdults and children 15 years of age and older\n"
  private val explicit = "20 mg tablet/caplet: 20 mg to 40 mg every 6 to 8 hours, as required,\nnot to exceed 80 mg per day."
  private val aspirin = CanadianProduct("02150336", 19475, "ASPIRIN EXTRA STRENGTH",
    Vector("ACETYLSALICYLIC ACID 500 MG"), Vector("TABLET"), Vector("ORAL"), Some("500 mg"), Vector("aspirin"))
  private val leaflet = "PATIENT MEDICATION INFORMATION\nASPIRIN® Extra Strength\nacetylsalicylic acid (ASA) tablets, USP, 500mg"
  private val pain = "How to take ASPIRIN® Extra Strength:\nUsual dose:\n" +
    "Adults >=18 years: Dose for Pain And Fever: 1 or 2 tablets with a glass (250mL) of milk or water\n" +
    "every 4 to 6 hours as necessary, up to 8 tablets daily\n" +
    "Dose for Migraine and Associated Symptoms (light and sound sensitivity): see instructions."
  private def inspect(text: String, selected: CanadianProduct = product): Task[Vector[RegimenSuggestion]] =
    read(Seq(text))(MonographRegimen.inspect(_, selected)._2)

  def spec = suite("Professional monograph dosage section")(
    test("skips contents and cross-references, counts blank pages") {
      for
        found <- locate("Table of Contents\n4 DOSAGE AND ADMINISTRATION", "",
          "See Dosage and Administration for details.", "4 DOSAGE AND ADMINISTRATION\n4.1 Dosing considerations")
      yield assertTrue(found.contains(4))
    },
    test("recognizes older unnumbered headings and leaves unknown layouts for manual navigation") {
      for
        old <- locate("Dosage and Administration:")
        missing <- locate("Dosage and Administration....... 7", "")
      yield assertTrue(old.contains(1), missing.isEmpty)
    },
    test("the matched Extra Strength patient leaflet retains the adult indication, whole-tablet alternatives and daily maximum") {
      for
        result <- read(Seq("4 DOSAGE AND ADMINISTRATION", leaflet, pain, pain))(MonographRegimen.inspect(_, aspirin))
        different <- read(Seq(leaflet, pain.replace("1 or 2", "2 or 3").replace("4 to 6", "5 to 7").replace("8 tablets", "9 tablets")))(
          MonographRegimen.inspect(_, aspirin))
      yield
        val suggestion = result._2.head
        val rule = suggestion.rule
        assertTrue(result._1.contains(3), result._2.size == 1, suggestion.page == 3,
          suggestion.dose == "500 mg", suggestion.frequency == "q4-6h PRN",
          suggestion.context.contains("Pain and fever in adults 18 years and older"), suggestion.evidence.contains("8 tablets daily"),
          !suggestion.evidence.contains("Migraine"), rule.maxSingleMg.contains(BigDecimal(1000)), rule.maxDailyMg.contains(BigDecimal(4000)),
          rule.violations(Some(Dose(750, "mg")), Some("Q4H")).map(_.field) == Vector("dose", "frequency"),
          rule.violations(Some(Dose(1, "g")), Some("Q6H PRN")).isEmpty,
          different._2.exists(s => s.dose == "1000 mg" && s.frequency == "q5-7h PRN" && s.rule.maxDailyMg.contains(BigDecimal(4500))))
    },
    test("a leaflet cannot supply another identity, presentation, indication or ambiguous/qualified administration") {
      val stale = Vector(aspirin.copy(brandName = "ASPIRIN"),
        aspirin.copy(ingredients = Vector("ACETYLSALICYLIC ACID 325 MG")), aspirin.copy(ingredientNames = Vector("aspirin", "other")),
        aspirin.copy(strength = Some("325 mg")), aspirin.copy(forms = Vector("CAPSULE")), aspirin.copy(routes = Vector("RECTAL")))
      val changed = Vector(Vector(pain), Vector(leaflet.replace("500mg", "325mg"), pain),
        Vector(leaflet, "PATIENT MEDICATION INFORMATION\nASPIRIN Regular Strength", pain),
        Vector(leaflet, pain.replace(">=18", ">=12")), Vector(leaflet, pain.replace("Pain And Fever", "Migraine")),
        Vector(leaflet, pain.replace("Usual dose:", "Other dose:")), Vector(leaflet, pain.replace("as necessary, ", "")),
        Vector(leaflet, pain.replace("8 tablets daily", "8 tablets daily unless otherwise directed")),
        Vector(leaflet, pain.replace("Dose for Migraine and Associated Symptoms", "Other instructions")),
        Vector(leaflet, pain.replace("Dose for Migraine and Associated Symptoms", "Dose for Pain and Fever")),
        Vector(leaflet, pain, "Adults >=18 years: Dose for Pain And Fever: Consult a clinician."),
        Vector(leaflet, pain, pain.replace("4 to 6", "6 to 8")), Vector(leaflet, pain, pain.replace("1 or 2", "ask about")))
      for
        wrong <- read(Seq(leaflet, pain))(file =>
          stale.map(p => MonographRegimen.inspect(file, p)._2))
        ambiguous <- ZIO.foreach(changed)(pages => read(pages)(MonographRegimen.inspect(_, aspirin)._2))
      yield assertTrue(wrong.forall(_.isEmpty), ambiguous.forall(_.isEmpty))
    },
    test("an unseen tablet with a product-matched leaflet can supply a simple adult dose without an analgesic indication") {
      val selected = CanadianProduct("00000091", 91, "North Tablet", Vector("EXAMPLE 15 MG"), Vector("TABLET"), Vector("ORAL"),
        Some("15 mg"), Vector("example"))
      val heading = "PATIENT MEDICATION INFORMATION\nNorth Tablet\nExample tablets USP, 15 mg"
      val dose = "How to take North Tablet:\nUsual dose:\nAdults: Take one tablet once daily.\nOverdose:"
      for
        valid <- read(Seq(heading, dose))(MonographRegimen.inspect(_, selected)._2)
        unverified <- read(Seq(heading, dose.replace("once daily.", "once daily if the initial dose fails.")))(MonographRegimen.inspect(_, selected)._2)
      yield assertTrue(valid.exists(s => s.dose == "15 mg" && s.frequency == "QD" && s.page == 2), unverified.isEmpty)
    },
    test("each dose keeps its own frequency in a two-interval consumer passage") {
      val selected = CanadianProduct("00000091", 91, "Sample Tablets", Vector("EXAMPLE 25 MG"), Vector("TABLET"), Vector("ORAL"),
        Some("25 mg"), Vector("example"))
      val title = "PART III: CONSUMER INFORMATION\nSample Tablets\nExample Tablets USP, 25 mg"
      val dose = "PROPER USE OF THIS MEDICATION\nUsual dose:\nAdults and children 12 years and over: " +
        "Take 1 (every 4 hours) or 2 (every 6 to 8 hours) tablets as needed.\nDo not exceed 6 tablets in 24 hours, unless directed by a physician. " +
        "Do not use longer than 3 days for a fever or 5 days for pain relief.\nOverdose:"
      for result <- read(Seq(title, dose))(MonographRegimen.inspect(_, selected)._2)
      yield
        val first = result.head
        val rule = first.rule
        assertTrue(first.dose == "25 mg", first.frequency == "q4h PRN", rule.maxDailyMg.contains(BigDecimal(150)),
          rule.violations(Some(Dose(50,"mg")), Some("Q6-8H PRN")).isEmpty,
          rule.violations(Some(Dose(50,"mg")), Some("Q4H PRN")).map(_.field) == Vector("frequency"),
          rule.violations(Some(Dose(25,"mg")), Some("Q6H PRN")).nonEmpty,
          rule.violations(None, Some("Q4-8H PRN")).nonEmpty)
    },
    test("a professional table must match the product, active ingredient, strength, tablet count and 24-hour limits") {
      val selected = CanadianProduct("00000092", 92, "North", Vector("EXAMPLE 50 MG"), Vector("TABLET"), Vector("ORAL"),
        Some("50 mg"), Vector("example"))
      val heading = "4 DOSAGE AND ADMINISTRATION\n4.2 Recommended Dose and Dosage Adjustment\nMild to moderate pain or fever.\n" +
        "Adults: Single oral dose may be taken every 6 to 8 hours, as required, not to exceed the maximum daily dose (300 mg) in 24 hours.\n" +
        "Product\nStrength\n(example mg/tablet)\nSingle Oral Dose Maximum Daily Dose (300 mg)\n"
      val rows = "North\n50 mg 1 or 2 tablets 6 tablets\nNorth\n100 mg 1 tablet 3 tablets\n"
      val end = "Children: See children's formulations.\nOVERDOSAGE"
      for
        ok <- inspect(heading + rows + end, selected)
        duplicate <- inspect(heading + rows + rows + end, selected)
        wrongIngredient <- inspect(heading.replace("example mg/tablet", "unrelated mg/tablet") + rows + end, selected)
        wrongCap <- inspect(heading + rows.replace("6 tablets","8 tablets") + end, selected)
        wrongTitle <- inspect(heading + rows + end, selected.copy(brandName = "North XR"))
        damaged <- inspect(heading + "North\n50 mg ask a clinician\nOther\n50 mg 1 tablet 6 tablets\n" + end, selected)
        boundary <- inspect(heading + rows, selected)
      yield assertTrue(ok.exists(s => s.dose == "50 mg" && s.frequency == "q6-8h PRN" && s.rule.maxDailyMg.contains(BigDecimal(300))),
        duplicate.isEmpty, wrongIngredient.isEmpty, wrongCap.isEmpty, wrongTitle.isEmpty, damaged.isEmpty, boundary.isEmpty)
    },
    test("extracts the explicit written amount and retains the interval, PRN, limits and age group") {
      val source = group + "10 mg tablet: 10 mg once daily.\n" + explicit
      for result <- read(Seq("TABLE OF CONTENTS\n4 DOSAGE AND ADMINISTRATION", source))(MonographRegimen.inspect(_, product))
      yield assertTrue(result._1.contains(2), result._2 == Vector(RegimenSuggestion("20 mg", "q6-8h PRN", 2,
        "Immediate Release · Adults and children 15 years of age and older", explicit.replace("\n", " "),
        RegimenRule(1, 20, 40, 6, 8, true, None, Some(80)))))
    },
    test("derives limits, dose range and an as-needed interval from the same verified page") {
      val source = group + "20 mg tablet: 20 mg to 0.06 g every 4 to 6 hours, as needed, " +
        "not to exceed 40 mg per single dose. Taken in divided doses, not greater than 0.1 g EXAMPLE in 24 hours."
      for result <- inspect(source)
      yield
        val rule = result.head.rule
        def fields(amount: String, unit: String, frequency: String) =
          rule.violations(Some(Dose(BigDecimal(amount), unit)), Some(frequency)).map(_.field)
        assertTrue(rule == RegimenRule(1, 20, 60, 4, 6, true, Some(40), Some(100)),
          fields("19", "mg", "Q3H PRN") == Vector("dose", "frequency"),
          fields("50", "mg", "Q6H PRN") == Vector("dose"),
          fields("0.04", "g", "Q5H PRN").isEmpty,
          fields("30000", "mcg", "Q4-6H PRN").isEmpty,
          fields("40", "mg", "Q4H PRN").isEmpty,
          fields("20", "ml", "Q6H PRN") == Vector("dose"),
          fields("20", "mg", "Q6H") == Vector("frequency"),
          fields("20", "mg", "PRN") == Vector("frequency"),
          fields("20", "mg", "Q5-7H PRN") == Vector("frequency"),
          rule.violations(None, None).isEmpty)
    },
    test("a separately labelled initial tablet dose never approves a conditional escalation or invents PRN") {
      val first = "20 mg tablet/caplet: Take 1 every 4 to 6 hours. If pain or fever does not respond to 1 tablet/caplet, " +
        "take 2 tablets/caplets at next dose. Do not take more than 12 tablets/caplets per day."
      for
        valid <- inspect(group + first)
        changed <- inspect(group + first.replace("at next dose", "immediately"))
        forms <- inspect(group + first.replace("12 tablets/caplets", "12 capsules"))
      yield
        val draft = valid.head
        assertTrue(draft.dose == "20 mg", draft.frequency == "q4-6h", draft.context.contains("Initial dose"),
          draft.rule.violations(Some(Dose(40, "mg")), Some("4H")).map(_.field) == Vector("dose"),
          draft.rule.violations(None, Some("4-6H PRN")).map(_.field) == Vector("frequency"),
          changed.isEmpty, forms.isEmpty)
    },
    test("scheduled intervals account for the written 24-hour maximum and exact-once-daily equivalence") {
      val source = group + "20 mg tablet: 20 mg to 60 mg every 5 to 6 hours, not to exceed 0.2 g per day."
      for
        matched <- inspect(source)
        daily <- inspect(group + "20 mg tablet: 20 mg once daily.")
      yield
        val rule = matched.head.rule
        val once = daily.head.rule
        assertTrue(rule.violations(Some(Dose(40,"mg")), Some("Q5H")).isEmpty,
          rule.violations(Some(Dose(50,"mg")), Some("Q6H")).isEmpty,
          rule.violations(Some(Dose(50,"mg")), Some("Q5H")).map(_.field) == Vector("dose", "frequency"),
          once.violations(None, Some("QD")).isEmpty, once.violations(None, Some("Q24H")).isEmpty,
          once.violations(None, Some("Q24H PRN")).map(_.field) == Vector("frequency"),
          once.violations(None, Some("BID")).map(_.field) == Vector("frequency"),
          once.copy(minHours = 20).violations(None, Some("QD")).map(_.field) == Vector("frequency"))
    },
    test("matches product strength and form independently of dose, includes limits in separate paragraphs") {
      val fixed = group + "20 mg tablet: 40 mg every 12 hours.\n\nDo not exceed 80 mg per day."
      for
        candidate <- inspect(fixed)
        otherStrength <- inspect(fixed, product.copy(ingredients = Vector("EXAMPLE 40 MG")))
        wrongForm <- inspect(fixed, product.copy(forms = Vector("CAPSULE")))
        modifiedRelease <- inspect(fixed, product.copy(forms = Vector("TABLET (DELAYED-RELEASE)")))
        combination <- inspect(fixed, product.copy(ingredients = Vector("EXAMPLE 20 MG", "OTHER 1 MG")))
      yield assertTrue(candidate.map(_.dose) == Vector("40 mg"), candidate.forall(_.evidence.endsWith("80 mg per day.")),
        otherStrength.isEmpty, wrongForm.isEmpty, modifiedRelease.isEmpty, combination.isEmpty)
    },
    test("unknown, conditional, competing, or indication-specific rules never yield a default draft") {
      val rows = Vector(
        explicit + "\n20 mg tablet: 40 mg once daily.",
        explicit + "\n20 mg tablet: consult physician before increasing.",
        explicit + "\n20 mg tablet for migraine: consult physician before increasing.",
        explicit + "\n\nIf symptoms persist take an extra dose.",
        explicit + "\n\nThe dose must be reduced in certain patients.",
        "20 mg tablet: 20 mg every 4 to 4 hours.",
        "20 mg tablet: 20 mg once daily, not to exceed 80 mg per day unless a physician directs.",
        "20 mg tablet: 5 mg/kg once daily.",
        "20 mg tablet: 20 mg once daily then 40 mg after one week.",
        "20 mg tablet: take one as directed."
      )
      for
        rejected <- ZIO.foreach(rows)(row => inspect(group + row))
        restricted <- inspect(group.replace("Immediate Release:", "Hepatic impairment\nImmediate Release:") + explicit)
        later <- inspect("4 DOSAGE AND ADMINISTRATION\n5 OVERDOSAGE\n" + group.dropWhile(_ != '\n') + explicit)
        continued <- read(Seq(group + explicit, "The dose must be reduced in certain patients."))(MonographRegimen.inspect(_, product))
        dailyPrn <- inspect(group + "20 mg tablet: 20 mg once daily as needed.")
      yield assertTrue(rejected.forall(_.isEmpty), restricted.isEmpty, later.isEmpty, continued._2.isEmpty, dailyPrn.map(_.frequency) == Vector("q24h PRN"))
    })
