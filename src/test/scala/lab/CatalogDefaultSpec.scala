package lab

import zio.*
import zio.json.*
import zio.test.*

object CatalogDefaultSpec extends ZIOSpecDefault:
  private val query = ProductSearchQuery("2099-01-01", "exa", 20)
  private val ingredient = RxConcept("1", "IN", "example")
  private val template = CanadianProduct("00000001", 1, "EXAMPLE", Vector("EXAMPLE 200 MG"),
    Vector("TABLET"), Vector("ORAL"), Some("200 mg"), Vector("example"))
  private def product(id: String, rows: CanadianProduct*): CanadianProductCandidates =
    CanadianProductCandidates(query.release, id, s"Product $id", rows.toVector)
  private def choose(products: CanadianProductCandidates*) = CatalogDefault.select(query, ingredient, products.toVector)
  private val equivalent = template.copy(din = "00000002", drugCode = 2, brandName = "Example Brand")
  private val selected = choose(product("10", template, equivalent))

  def spec = suite("Canadian catalog default")(
    test("selects a comparable plain strength and retains the verified ingredient, route, name and DIN") {
      val strong = template.copy(din = "00000003", strength = Some("0.4 g"))
      val junior = template.copy(din = "00000004", brandName = "JUNIOR EXAMPLE", strength = Some("0.1 g"))
      val suspension = junior.copy(forms = Vector("SUSPENSION"), strength = Some("50 mg/5 ml"))
      val order = choose(product("30", suspension), product("21", junior), product("20", strong),
        product("10", equivalent, template))
      assertTrue(order == selected, order.status == "selected", order.item.exists(i =>
        i.din == template.din && i.ingredientNames == template.ingredientNames && i.routes == template.routes &&
          i.strength == template.strength && i.brandName == template.brandName && i.rxcui == "10"),
        !order.toJson.contains("equivalents"))
    },
    test("uses the document's strength before ranking or selecting an equivalent DIN") {
      val strong = template.copy(din = "00000003", strength = Some("0.4 g"))
      val liquid = template.copy(din = "00000004", forms = Vector("SOLUTION"), strength = Some("400 mg/ml"))
      val products = Vector(product("10", template), product("20", strong), product("30", liquid))
      def forStrength(s: String) = CatalogDefault.select(query.copy(strength = ProductStrength.parse(s)), ingredient, products)
      val selected = forStrength("400mg")
      assertTrue(selected.item.exists(i => i.rxcui == "20" && i.din == strong.din),
        selected.equivalents == Vector(strong), forStrength("400000 mcg") == selected,
        forStrength("300 mg").status == "unsupported", choose(products*).item.exists(_.rxcui == "10"),
        CatalogDefault.select(query.copy(strength = ProductStrength.parse("400 mg")), ingredient,
          products :+ product("40", strong.copy(din = "00000005"))).status == "ambiguous")
    },
    test("incomparable formulations or distinct ingredient families require clarification") {
      val liquid = template.copy(forms = Vector("SOLUTION"), strength = Some("10 mg/ml"))
      val cream = template.copy(forms = Vector("CREAM"), routes = Vector("TOPICAL"), strength = None)
      val second = template.copy(ingredientNames = Vector("other"))
      assertTrue(choose(product("10", liquid), product("11", cream)).status == "ambiguous",
        choose(product("10", liquid)).status == "selected",
        choose(product("10", template), product("11", template)).status == "ambiguous",
        choose(product("10", second)).status == "unsupported",
        CatalogDefault.select(query, RxConcept("42","BN","brand"), Vector(product("10", template), product("11", second))).status == "ambiguous")
    },
    test("prefers a cached supported regimen from an equivalent DIN before considering downloads") {
      for
        calls <- Ref.make(Vector.empty[(String,Boolean)])
        result <- CatalogDefault.withRegimen(selected, None) { (_, p, cold) =>
          calls.update(_ :+ (p.din -> cold)).as(Option.when(p == equivalent)(true))
        }
        seen <- calls.get
      yield assertTrue(result.item.exists(_.din == equivalent.din), result.regimenVerified,
        seen == Vector(template.din -> false, equivalent.din -> false))
    },
    test("a cold confirmation skips a nonmatching PDF and retains the exact RxCUI when another DIN works") {
      for
        result <- CatalogDefault.withRegimen(selected, Some("10")) { (_, p, cold) =>
          ZIO.succeed(Option.when(cold)(p == equivalent))
        }
        stale <- CatalogDefault.withRegimen(selected, Some("11"))((_,_,_) => ZIO.dieMessage("mismatched pin consulted")).either
      yield assertTrue(result.regimenVerified, result.item.exists(i => i.rxcui == "10" && i.din == equivalent.din),
        stale.left.toOption.exists(_.isInstanceOf[ProductSearchFailure]))
    },
    test("an unverified presentation remains visible after at most four cold PDF attempts") {
      val equivalentSet = (1 to 9).map(i => template.copy(din = f"$i%08d", drugCode = i))
      val result = choose(product("10", equivalentSet*))
      for
        count <- Ref.make(0)
        checked <- CatalogDefault.withRegimen(result, Some("10")) { (_, _, cold) =>
          count.update(_ + (if cold then 1 else 0)).as(None)
        }
        attempts <- count.get
      yield assertTrue(attempts == 4, !checked.regimenVerified, checked.item.exists(_.din == template.din),
        checked.reason.contains("limit"))
    }
  )
