package lab

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.atomic.AtomicInteger
import zio.*
import zio.json.*
import zio.test.*

object ProductSearchSpec extends ZIOSpecDefault:
  private val release="2099-01-01"
  private val item=ProductSearchItem("10","synthetic aspirin tablet","SCD",release)
  private def lookup(query: ProductSearchQuery): Task[ProductSearchResponse] =
    ZIO.succeed(ProductSearchResponse("1",query.release,query.query,Vector(item),false))
  private def request(port: Int,path: String,method: String = "GET",origin: Option[String] = None,
      editor: Boolean = false): Task[HttpResponse[String]] =
    ZIO.attemptBlocking {
      val builder=HttpRequest.newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
        .timeout(java.time.Duration.ofSeconds(5)).method(method,HttpRequest.BodyPublishers.noBody())
      origin.foreach(builder.header("Origin",_))
      if editor then builder.header("X-Aurora-Client","vscode")
      HttpClient.newHttpClient().send(builder.build(),HttpResponse.BodyHandlers.ofString())
    }
  def spec = suite("Product autocomplete search")(
    test("normalizes case and whitespace while retaining literal punctuation") {
      val parsed=ProductSearchQuery.parse(s"release=$release&q=%20%20ASPI%20%20RIN%20&limit=7")
      assertTrue(parsed == Right(ProductSearchQuery(release,"aspi rin",7)))
    },
    test("rejects absent, duplicate, unknown and malformed parameters") {
      val invalid=Vector(null,"",s"release=$release&q=as&q=asp",s"release=$release&q=as&patient=secret",
        s"release=$release&q=%ZZ",s"release=$release&q=as&limit=1.5",s"release=$release&q=as&limit=0")
      assertTrue(invalid.forall(ProductSearchQuery.parse(_).isLeft))
    },
    test("enforces prefix length, real release date and limit bounds") {
      val invalid=Vector(s"release=$release&q=a",s"release=$release&q=${"a"*101}",
        s"release=$release&q=ab&limit=21","release=2099-02-30&q=ab","release=0000-01-01&q=ab",s"release=$release&q=ab%00")
      assertTrue(invalid.forall(ProductSearchQuery.parse(_).isLeft),
        ProductSearchQuery.parse(s"release=$release&q=${"a"*100}&limit=20").isRight)
    },
    test("SQL prefix treats wildcard metacharacters as literals") {
      assertTrue(ProductSearchQuery.literalPrefix("as%_\\") == "as\\%\\_\\\\%")
    },
    test("long-lived HTTP service accepts repeated requests and returns IDs and release") {
      ZIO.scoped {
        for
          port <- ProductSearchService.start(0,lookup)
          first <- request(port,s"/products?release=$release&q=ASPI")
          second <- request(port,s"/products?release=$release&q=aspir")
        yield assertTrue(first.statusCode == 200,second.statusCode == 200,
          first.body.fromJson[ProductSearchResponse] == Right(ProductSearchResponse("1",release,"aspi",Vector(item),false)),
          first.headers.firstValue("Access-Control-Allow-Origin").isEmpty)
      }
    },
    test("bad input is rejected before invoking repository") {
      ZIO.scoped {
        val calls=new AtomicInteger()
        for
          port <- ProductSearchService.start(0,q => { calls.incrementAndGet(); lookup(q) })
          response <- request(port,s"/products?release=$release&q=a")
        yield assertTrue(response.statusCode == 400,calls.get == 0,
          response.body.fromJson[ProductSearchError].toOption.exists(_.code == "INVALID_SEARCH_QUERY"))
      }
    },
    test("catalog GET is read-only and POST requires an explicit RxCUI from the local editor") {
      ZIO.scoped {
        val path = s"/default-product?release=$release&q=EXA"
        for
          pins <- Ref.make(Vector.empty[Option[String]])
          port <- ProductSearchService.start(0, lookup, defaultProduct = Some((q, pin) =>
            pins.update(_ :+ pin).as(CatalogDefaultResult.noMatch(q))))
          get <- request(port, path, editor = true)
          post <- request(port, path + "&rxcui=123", "POST", editor = true)
          noPin <- request(port, path, "POST", editor = true)
          extra <- request(port, path + "&limit=1", editor = true)
          unauthorized <- request(port, path)
          fromBrowser <- request(port, path + "&rxcui=123", "POST", Some("https://example.com"), editor = true)
          seen <- pins.get
        yield assertTrue(get.statusCode == 200, post.statusCode == 200, noPin.statusCode == 400,
          extra.statusCode == 400, unauthorized.statusCode == 403, fromBrowser.statusCode == 403,
          seen == Vector(None, Some("123")), get.body.fromJson[CatalogDefaultResult].toOption.exists(r =>
            r.query == "exa" && r.release == release && r.status == "not-found"))
      }
    },
    test("accepts an explicit mass on discovery and confirmation, and rejects invalid or duplicate strengths before lookup") {
      ZIO.scoped {
        val path = s"/default-product?release=$release&q=exa"
        val invalid = Vector("strength=", "strength=0mg", "strength=-4mg", "strength=5", "strength=5mL",
          "strength=5mg%2FmL", "strength=5e2mg", "strength=5mg&strength=5mg", "strength=5%0Amg")
        for
          requests <- Ref.make(Vector.empty[(Option[ProductStrength], Option[String])])
          port <- ProductSearchService.start(0, lookup, defaultProduct = Some((q, pin) =>
            requests.update(_ :+ (q.strength -> pin)).as(CatalogDefaultResult.noMatch(q))))
          get <- request(port, path + "&strength=0.5+G", editor = true)
          post <- request(port, path + "&strength=500MG&rxcui=21", "POST", editor = true)
          bad <- ZIO.foreach(invalid)(suffix => request(port, path + "&" + suffix, editor = true))
          seen <- requests.get
        yield assertTrue(get.statusCode == 200, post.statusCode == 200, bad.forall(_.statusCode == 400),
          seen == Vector(ProductStrength.parse("500mg") -> None, ProductStrength.parse("500000mcg") -> Some("21")))
      }
    },
    test("unknown release and database failures return JSON without internal details") {
      ZIO.scoped {
        for
          unavailable <- ProductSearchService.start(0,_ => ZIO.fail(ProductSearchFailure(404,"RXNORM_RELEASE_UNAVAILABLE","Not ready")))
          broken <- ProductSearchService.start(0,_ => ZIO.fail(new IllegalStateException("private database details")))
          first <- request(unavailable,s"/products?release=$release&q=aspi")
          second <- request(broken,s"/products?release=$release&q=aspi")
        yield assertTrue(first.statusCode == 404,second.statusCode == 503,
          second.body.fromJson[ProductSearchError].toOption.exists(_.code == "SEARCH_UNAVAILABLE"),
          !second.body.contains("private database details"))
      }
    },
    test("rejects browser origins, non-GET methods and unknown routes") {
      ZIO.scoped {
        for
          port <- ProductSearchService.start(0,lookup)
          origin <- request(port,s"/products?release=$release&q=aspi",origin=Some("https://example.com"))
          method <- request(port,s"/products?release=$release&q=aspi",method="POST")
          path <- request(port,"/products/other")
        yield assertTrue(origin.statusCode == 403,method.statusCode == 405,path.statusCode == 404)
      }
    }
  )
