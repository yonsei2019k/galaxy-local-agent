package com.user.localagent.web

import com.user.localagent.core.VerificationState
import com.user.localagent.tools.readToolResult
import com.user.localagent.tools.readGovernmentServicePage
import com.user.localagent.core.ToolCall
import com.user.localagent.core.connections.GovernmentService
import com.user.localagent.core.connections.GovernmentServiceCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.time.Instant

/** Entirely synthetic injected responses. No live requests, accounts or user datasets. */
class PublicWebClientTest {
    private val timestamp="2030-01-01T00:00:00Z"
    private fun response(url:String,body:String,type:String="text/html")=PublicWebResponse(200,url,type,body.toByteArray())
    private fun client(transport:PublicWebTransport)=PublicWebClient(transport){Instant.parse(timestamp)}
    @Test fun publicPageLinksOfferAnotherReadWithoutOpeningIt()=runBlocking {
        for (url in listOf("https://service.example.com/start/index.html","https://library.example.org/start/index.html")) {
            val origin=url.substringBefore("/start/")
            val body="""<base href="https://elsewhere.example.net/">
                <nav><a href="../hours.html">Opening hours</a><a href="/help">Access services</a>
                <a href="/help">Duplicate label</a><a href="/signed?key=opaque">Account</a>
                <a href="https://elsewhere.example.net/help">Offsite</a>
                <a href="/internal#secret">Fragment</a><a href="javascript:alert(0)">Script</a>
                <a href="/operator" download>Download</a><span hidden><a href="/secret">Hidden</a></span></nav>
                <form><a href="/send">Send</a></form><main><p>Public introduction.</p></main>"""
            val requested=mutableListOf<String>()
            val public=client { address,_->requested+=address;response(url,body) }
            val result=public.readToolResult("fixture",url)
            assertEquals(VerificationState.VERIFIED,result.verification)
            val observed=Json.parseToJsonElement(result.content).jsonObject
            assertEquals(listOf(url),requested)
            assertEquals("Public introduction.",observed.getValue("text").jsonPrimitive.content)
            val candidates=observed.getValue(PublicNavigationCandidates.KEY).jsonArray
            assertEquals(setOf("$origin/hours.html","$origin/help"),
                candidates.map{it.jsonObject.getValue("url").jsonPrimitive.content}.toSet())
            val raw=JsonObject(observed+mapOf("publicExcerpt" to JsonPrimitive("Public introduction.")))
            val projected=checkNotNull(com.user.localagent.externalagent.CloudPublicSearchProjection.from(
                "read_webpage",result.copy(content=raw.toString())))
            assertEquals(candidates,Json.parseToJsonElement(projected.content).jsonObject[PublicNavigationCandidates.KEY])
        }
    }

    @Test fun publicContentAndMenuLinksSurviveACrowdedHeader()=runBlocking {
        val url="https://service.example.com/start/"
        val header=(1..30).joinToString("") { """<a href="/header/$it">Header entry $it</a>""" }
        val listing=(1..30).joinToString("") { """<a href="/articles/$it">Article $it</a>""" }
        val body="""<header>$header</header><nav><a href="/welcome">Welcome guide</a></nav>
            <main><a href="/support">Support guide</a>$listing</main>"""
        val page=client { _,_->response(url,body) }.fetchPage(url)
        val links=page.navigationCandidates.map { it.jsonObject.getValue("url").jsonPrimitive.content }
        assertEquals(20,links.size)
        assertEquals("https://service.example.com/support",links.first())
        assertEquals("https://service.example.com/welcome",links[12])
    }

    @Test fun publicTabsKeepTheirIdentityWithoutForwardingPrivateOrUnknownValues()=runBlocking {
        val page="https://service.example.com/guide?tab=1"
        val body="""<main><p>Public guide</p>
            <a href="?tab=2">Second tab</a>
            <a href="/help?menuId=accessibility&amp;tab=2">Accessibility guide</a>
            <a href="/help?tab=2&amp;token=fixture">Token</a>
            <a href="/help?tab=1&amp;tab=2">Ambiguous</a>
            <a href="/help?tab=%32">Encoded</a>
            <a href="/help?section=arbitrary-private-value">Unknown selector</a></main>"""
        val result=client { _,_->response(page,body) }.readToolResult("fixture",page)
        val data=Json.parseToJsonElement(result.content).jsonObject
        val links=data.getValue(PublicNavigationCandidates.KEY).jsonArray.map { it.jsonObject.getValue("url").jsonPrimitive.content }
        assertEquals(listOf("https://service.example.com/guide?tab=2","https://service.example.com/help?menuId=accessibility&tab=2"),links)
        val projection=com.user.localagent.externalagent.CloudPublicSearchProjection
        fun receipt(url:String)=result.copy(content=JsonObject(data+mapOf(
            "url" to JsonPrimitive(url),"publicExcerpt" to JsonPrimitive("Public guide"))).toString())
        assertNotNull(projection.from("read_webpage",receipt(links.last())))
        assertNull(projection.from("read_webpage",receipt("https://service.example.com/help?tab=2&state=private")))
    }

    @Test fun publicReadFindsAnAnchoredDefinitionAfterThePagePreviewLimit()=runBlocking {
        val url="https://docs.example.com/library/reference.html"
        val body="<title>Reference</title><main><p>"+"Introduction. ".repeat(1700)+
            "</p><dl><dt id='other'>OTHER_DEFINITION</dt><dd>OTHER_DESCRIPTION</dd>"+
            "<dt id='Example.backup'>backup()</dt><dd>Works while other clients use the database.</dd>"+
            "<dd>Progress reports the status and page counts.</dd><dt id='next'>NEXT_DEFINITION</dt></dl></main>"
        val public=client { requested,_->assertEquals(url,requested);response(url,body) }
        val result=public.readToolResult("fixture","$url#Example.backup")
        val content=Json.parseToJsonElement(result.content).jsonObject
        assertEquals(VerificationState.VERIFIED,result.verification)
        assertEquals(JsonPrimitive(url),content["url"])
        val text=content.getValue("text").jsonPrimitive.content
        assertTrue(text.contains("Works while other clients use the database."))
        assertTrue(text.contains("Progress reports the status and page counts."))
        assertFalse(text.contains("Introduction"))
        assertFalse(text.contains("OTHER_"))
        assertFalse(text.contains("NEXT_"))
    }

    @Test fun anchoredReadUsesVisibleContentOnlyAndHonorsHeadingBoundaries()=runBlocking {
        val url="https://docs.example.com/reference.html"
        val body="<main><p>GENERAL_INTRODUCTION</p><h2 id='operation'>Operation</h2>"+
            "<p>EXPECTED_TEXT</p><p hidden>HIDDEN_TEXT</p><h3>Details</h3><p>DETAILS</p>"+
            "<h2>Next section</h2><p>UNRELATED</p><section hidden id='private'>PRIVATE_FIXTURE</section></main>"
        val public=client { _,_->response(url,body) }
        val selectedPage=public.fetchPage("$url#operation")
        assertEquals("$url#operation",selectedPage.selectedSectionAddress)
        assertEquals(url,selectedPage.url)
        val selected=selectedPage.text
        assertTrue(selected.contains("EXPECTED_TEXT"))
        assertTrue(selected.contains("DETAILS"))
        assertFalse(selected.contains("UNRELATED"))
        assertFalse(selected.contains("HIDDEN_TEXT"))
        val hiddenPage=public.fetchPage("$url#private")
        assertEquals(null,hiddenPage.selectedSectionAddress)
        val hidden=hiddenPage.text
        assertTrue(hidden.contains("GENERAL_INTRODUCTION"))
        assertFalse(hidden.contains("PRIVATE_FIXTURE"))
        val redirected=client{_,_->response("https://redirect.example.com/reference.html",body)}
        assertTrue(redirected.fetchPage("$url#operation").text.contains("GENERAL_INTRODUCTION"))
    }

    @Test fun campgroundSourceExportsTheOfficialLayoutWithoutReadingInventory()=runBlocking {
        val page="https://m.thankqcamping.com/resv/view.hbb?cseq=987654&path=RP"
        val mapPath="/file/2030/01/01/layout.jpg"
        fun html(path:String)="""<title>시험 캠핑장</title><main>예약 안내</main>
            <section id="view_map"><div class="sec_title"><p class="tit">배치도</p></div>
            <div class="pic"><img src="$path"></div></section>"""
        suspend fun read(href:String,body:String)=client {_,_->response(href,body)}.readToolResult("fixture",href)
        val result=read(page,html(mapPath))
        assertEquals(VerificationState.VERIFIED,result.verification)
        val extracted=Json.parseToJsonElement(result.content).jsonObject.getValue("campMap").jsonObject
        assertEquals(JsonPrimitive(page.substringBefore("&")),extracted["mapUrl"])
        assertEquals(JsonPrimitive("https://m.thankqcamping.com$mapPath"),extracted["mapImageUrl"])
        assertFalse("availableSites" in extracted)
        val projection=com.user.localagent.externalagent.CloudPublicSearchProjection.from("read_webpage",result)
        assertEquals(extracted,Json.parseToJsonElement(checkNotNull(projection).content).jsonObject["campMap"])
        for ((url,source) in listOf(page to "https://other.example.com$mapPath",
            page to "$mapPath?token=fixture",page.replace("/view.hbb","/pop_mapview.hbb") to mapPath))
            assertFalse("campMap" in Json.parseToJsonElement(read(url,html(source)).content).jsonObject)
    }

    @Test fun governmentProbeRequiresTheCorrectOfficialPublicPageAndNeverExportsItsBody() = runBlocking {
        val url = GovernmentService.RESIDENCY.url
        val call = ToolCall("gov-read", GovernmentServiceCatalog.GET, buildJsonObject {
            put("service", GovernmentService.RESIDENCY.id)
            put("inspect", true)
        })
        val page = "<title>주민등록표 등본(초본) 발급 | 정부24</title>" +
            "<main>주민등록표 신청방법 인터넷 수수료 안내 <form>PRIVATE_FIXTURE</form></main>"
        val success = client { requested, _ ->
            assertEquals(url, requested)
            response(url, page)
        }.readGovernmentServicePage(call)
        assertEquals(VerificationState.VERIFIED, success.verification)
        assertTrue(success.content.contains("public_information_observed"))
        assertTrue(success.content.contains(timestamp))
        assertFalse(success.content.contains("PRIVATE_FIXTURE"))
        val failed = listOf(
            response(url.replace("www.gov.kr", "example.com"), page),
            response(url.replace("13100000015", "13100000016"), page),
            response(url + "&CappBizCD=13100000015", page),
            response(url, "<title>주민등록표 발급</title><main>주민등록표 서비스 대기 중</main>"),
            PublicWebResponse(403, url, "text/html", ByteArray(0)),
        )
        for (row in failed) {
            val result = client { _, _ -> row }.readGovernmentServicePage(call)
            assertTrue(result.effectNotApplied)
            assertEquals(VerificationState.FAILED, result.verification)
            assertTrue(result.content.contains("public_page_unverified"))
        }
    }

    @Test fun mixedPublicHelpExportsOnlyCompleteSafeBlocks()=runBlocking {
        val url="https://example.com/help"
        val web=client { _,_->response(url,"""<main><dl><dt>Receipt</dt><dd>Open the archive.</dd></dl>
            <form><p>FORM_VALUE</p></form><dl><dt>Contact</dt><dd>fixture@example.invalid</dd></dl></main>""") }
        val result=web.readToolResult("read",url)
        val safe=com.user.localagent.externalagent.CloudPublicSearchProjection.from("read_webpage",result)
        assertNotNull(safe)
        assertTrue(safe!!.content.contains("Open the archive."))
        assertFalse(safe.content.contains("FORM_VALUE"))
        assertFalse(safe.content.contains("Contact"))
        assertFalse(safe.content.contains("@"))
    }

    @Test fun publicArticleRemainsReadableWhenSiteNavigationContainsAccountInformation()=runBlocking {
        val url="https://example.com/guide"
        val web=client { _,_->response(url,"""<div id="headerWrap">비밀번호 찾기</div>
            <div class="subContents"><dl><dt>발급 조건</dt><dd>진도를 확인하세요.</dd></dl></div>
            <div id="footerWrap">fixture@example.invalid</div>""") }
        assertEquals("발급 조건 진도를 확인하세요.",web.fetchPage(url).text)
    }

    @Test fun failedSearchProviderFallsBackToObservedYahooProductLink()=runBlocking {
        val web=client {url,_->if(url.contains("duckduckgo"))PublicWebResponse(202,url,"text/html","challenge".toByteArray())else response(url,"""
            <a href="https://www.coupang.com/vp/products/987"><div>쿠팡</div><h3>샤오미 공기청정기 4</h3></a><div><p>Public source snippet</p></div>
        """)}
        val report=web.search("샤오미 공기청정기 쿠팡")
        assertEquals(2,report.requestCount);assertEquals("Yahoo Search",report.items.single().source)
        assertEquals("https://www.coupang.com/vp/products/987",report.items.single().url)
        assertNull(report.items.single().offer)
    }
    @Test fun explicitRequestBudgetStopsBeforeTryingAnotherProvider()=runBlocking {
        var calls=0
        val report=client {url,_->calls++;PublicWebResponse(202,url,"text/html",byteArrayOf())}.search("샤오미 공기청정기",maxRequests=1)
        assertEquals(1,calls);assertEquals(1,report.requestCount);assertTrue(report.items.isEmpty())
    }

    @Test fun generalSearchPreservesObservedCandidatesForSemanticAssessment()=runBlocking {
        val calls=mutableListOf<String>()
        val web=client {url,_->calls+=url;response(url,"""
            <html><a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.coupang.com%2Fvp%2Fproducts%2F123&amp;rut=x">샤오미 공기청정기 컴팩트</a>
            <a class="result__snippet">Synthetic public listing snippet</a>
            <a class="result__a" href="https://example.com/tax">홈택스 세금 신고</a></html>
        """)}
        val report=web.search("샤오미 공기청정기 쿠팡")
        assertEquals(1,calls.size)
        assertEquals(1,report.requestCount)
        assertEquals(listOf("https://www.coupang.com/vp/products/123","https://example.com/tax"),report.items.map {it.url})
        assertTrue(report.items.all {it.fetchedAt==timestamp&&it.offer==null})
        assertTrue(report.items.all {it.source=="DuckDuckGo public search"})
    }

    @Test fun explicitSiteScopeStillExcludesOtherHosts()=runBlocking {
        val web=client {url,_->response(url,if(url.contains("duckduckgo"))"<html>No matching items</html>"else
            "<rss><channel><item><title>홈택스 로그인</title><link>https://example.com/tax</link><description>세금 신고</description></item></channel></rss>","text/xml")}
        val report=web.search("샤오미 공기청정기 site:coupang.com")
        assertTrue(report.items.isEmpty())
        assertTrue(report.partial)
        assertTrue(report.errors.isNotEmpty())
        assertEquals(3,report.requestCount)
    }

    @Test fun documentationCandidatesNeedNotRepeatEveryWordOfTheOwnersRequest()=runBlocking {
        val web=client {url,_->response(url,"""
            <a class="result__a" href="https://developers.kakao.com/docs/ko/kakaotalk-message/common">카카오톡 메시지 API</a>
            <a class="result__snippet">서비스 사용자 간 메시지 발송 기능을 소개합니다.</a>
        """)}
        val report=web.search("카카오톡에 직접 연결할 수 있는 방법을 찾아봐",maxRequests=1)
        assertEquals(1,report.requestCount)
        assertEquals("https://developers.kakao.com/docs/ko/kakaotalk-message/common",report.items.single().url)
        assertEquals("카카오톡 메시지 API",report.items.single().title)
        assertEquals(timestamp,report.items.single().fetchedAt)
        assertNull(report.items.single().offer)
    }

    @Test fun shoppingFallbackStillRequiresProductIdentityAndExcludesAccessories()=runBlocking {
        val web=client {url,_->response(url,if(url.contains("danawa"))react(buildJsonArray {})else """
            <a class="result__a" href="https://example.com/wrong-model">샤오미 공기청정기 AC-M16-SC</a>
            <a class="result__a" href="https://example.com/filter">샤오미 공기청정기 AC-M18-SC 호환 필터</a>
            <a class="result__a" href="https://example.com/correct-model">샤오미 공기청정기 AC-M18-SC</a>
        """)}
        val report=web.searchShopping("샤오미 공기청정기 AC-M18-SC",maxRequests=2)
        assertEquals(2,report.requestCount)
        assertEquals("https://example.com/correct-model",report.items.single().url)
        assertNull(report.items.single().offer)
        assertTrue(report.partial)
    }

    @Test fun comparisonFeedKeepsDeviceVariantAndExcludesFilterAdvertisementAndWrongProduct()=runBlocking {
        val records=buildJsonArray {
            add(product("11","샤오미 미에어 4 컴팩트 AC-M18-SC","188810","공기청정기",specs=listOf("공기청정기","16~27㎡","CADR","230㎥/h","필터점검/교체알림")))
            add(product("12","샤오미 공기청정기 호환 필터","7850","공기청정기"))
            add(product("13","샤오미 공기청정기 광고 상품","90000","공기청정기").let {JsonObject(it+ mapOf("isAd" to JsonPrimitive(true)))})
            add(product("14","Synthetic vacuum","1000","청소기"))
        }
        val web=client {url,_->response(url,react(records))}
        val report=web.searchShopping("샤오미 공기청정기")
        assertEquals(1,report.items.size)
        val item=report.items.single()
        assertTrue(item.title.contains("AC-M18-SC"))
        assertEquals("188810",item.offer?.price)
        assertEquals("KRW",item.offer?.currency)
        assertEquals("https://prod.danawa.com/info/?pcode=11",item.url)
        assertTrue(item.offer!!.priceSource.contains("not checkout"))
        assertNull(item.offer?.availability)
        assertEquals(1,report.requestCount)
        assertTrue(item.snippet.startsWith("다나와 표시 사양:"))
        assertTrue(item.snippet.contains("16~27㎡ · CADR · 230㎥/h · 필터점검/교체알림"))
        assertFalse(item.snippet.contains("소음"))
    }

    @Test fun requestedCoupangRetainsActualDirectLinkWithoutInventingPriceFromAnotherMerchant()=runBlocking {
        val records=buildJsonArray {add(product("21","샤오미 공기청정기 4","120000","공기청정기","다른 판매처"))}
        val web=client {url,_->response(url,if(url.contains("danawa"))react(records)else """
            <a href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.coupang.com%2Fvp%2Fproducts%2F456" class="result__a">샤오미 공기청정기4 - 쿠팡</a>
            <a class="result__snippet">Public result; price not verified.</a>
        """)}
        val report=web.searchShopping("쿠팡에서 샤오미 공기청정기 최저가 제품링크하나 찾아주고 다른 상품중에 가성비가 가장 좋은 것도 좀 찾아줘","coupang")
        assertEquals(1,report.items.size)
        assertEquals("https://www.coupang.com/vp/products/456",report.items.single().url)
        assertNull(report.items.single().offer)
        assertEquals("쿠팡",report.items.single().merchant)
        assertTrue(report.errors.isNotEmpty())
        assertEquals(2,report.requestCount)
    }

    @Test fun wrongStoreHitDoesNotUseUpFallbackOrHideMatchingDirectLink()=runBlocking {
        val records=buildJsonArray {add(product("21","샤오미 공기청정기 AC-M18-SC","120000","공기청정기","쿠팡"))}
        val web=client {url,_->response(url,when {
            url.contains("danawa")->react(records)
            url.contains("duckduckgo")->"""
                <a class="result__a" href="https://item.gmarket.co.kr/products/123">샤오미 공기청정기 AC-M18-SC</a>
            """
            else->"""
                <a href="https://www.coupang.com/vp/products/456"><h3>샤오미 공기청정기 AC-M18-SC</h3></a>
            """
        })}
        val limited=web.searchShopping("샤오미 공기청정기 AC-M18-SC","coupang",limit=1,maxRequests=2)
        assertEquals(2,limited.requestCount)
        assertEquals("https://prod.danawa.com/info/?pcode=21",limited.items.single().url)
        val report=web.searchShopping("샤오미 공기청정기 AC-M18-SC","coupang",limit=1)
        assertEquals(3,report.requestCount)
        assertEquals("https://www.coupang.com/vp/products/456",report.items.single().url)
        assertNull(report.items.single().offer)
    }

    @Test fun additionalPlannerStoresUseTheirActualHostAndStayWithinSearchBudget()=runBlocking {
        for((store,host)in listOf("11st" to "www.11st.co.kr","gmarket" to "item.gmarket.co.kr","amazon" to "www.amazon.co.jp")){
            val web=client {url,_->response(url,if(url.contains("danawa"))react(buildJsonArray {})else
                "<a class=\"result__a\" href=\"https://$host/products/123\">샤오미 공기청정기 synthetic listing</a>")}
            val report=web.searchShopping("샤오미 공기청정기",store)
            assertEquals(1,report.items.size)
            assertTrue(report.items.single().url.contains(host))
            assertNull(report.items.single().offer)
            assertEquals(2,report.requestCount)
        }
    }

    @Test fun onlyStructuredOffersWithCurrencyBecomeObservedPrices()=runBlocking {
        val web=client {url,_->response(url,"""
            <title>Synthetic product</title><div>Other marketing price 999 won</div>
            <script type="application/ld+json">{"@type":"Product","offers":[
            {"@type":"Offer","price":"100000","priceCurrency":"KRW","availability":"https://schema.org/InStock","priceValidUntil":"2030-01-03","shippingDetails":{"shippingRate":{"value":2500,"currency":"KRW"}}},
            {"@type":"Offer","price":"1"}]}</script>
        """)}
        val page=web.fetchPage("https://example.com/product")
        assertTrue(page.untrusted)
        assertEquals(1,page.offers.size)
        assertEquals("100000",page.offers.single().price)
        assertEquals("InStock",page.offers.single().availability)
        assertEquals("2030-01-03",page.offers.single().validThrough)
        assertEquals("https://example.com/product",page.offers.single().sourceUrl)
        assertFalse(page.text.contains("shippingDetails"))
    }

    @Test fun pageFailuresDistinguishHttpChallengeMediaAndEmptyBody() = runBlocking {
        val url = "https://example.com/public"
        suspend fun auditCode(response: PublicWebResponse): String {
            val failure = runCatching { client { _, _ -> response }.fetchPage(url) }.exceptionOrNull()
            return (failure as PublicPageReadException).auditCode
        }
        assertEquals("HTTP_STATUS_403", auditCode(response(url, "Forbidden").copy(statusCode = 403)))
        assertEquals("HTTP_STATUS", auditCode(response(url, "").copy(statusCode = 999)))
        assertEquals("UNSUPPORTED_CONTENT", auditCode(response(url, "data", "application/octet-stream")))
        assertEquals("ACCESS_CHALLENGE", auditCode(response(url, "<html>Verify that you are human</html>")))
        assertEquals("ACCESS_CHALLENGE", auditCode(response(url, "<title>Just a moment…</title>")))
        assertEquals("ACCESS_CHALLENGE", auditCode(response(url, "<body>자동입력 방지 문자를 입력해주세요</body>")))
        val emptyPage = client { _, _ -> response(url, """
            <html><head><title>Synthetic page</title>
            <meta name="description" content="Synthetic description"></head>
            <body><!-- no text --><script>loadContent()</script></body></html>
        """.trimIndent()) }
        val page = emptyPage.fetchPage(url)
        assertEquals("Synthetic page", page.title)
        assertTrue(page.text.isBlank())
        val result = emptyPage.readToolResult("empty", url)
        assertFalse(result.success)
        assertEquals(VerificationState.FAILED, result.verification)
        assertEquals("NO_READABLE_CONTENT", result.verificationSummary)
        assertTrue(result.effectNotApplied)
    }

    @Test fun aReadableBodyStillVerifiesWithHeadMetadataPresent() = runBlocking {
        val url = "https://example.com/public"
        val web = client { _, _ -> response(url, """
            <html><head><title>Synthetic page</title>
            <meta name="description" content="Synthetic description"></head>
            <body><p>Readable &amp; public text</p></body></html>
        """.trimIndent()) }
        assertEquals("Readable & public text", web.fetchPage(url).text)
        val result = web.readToolResult("readable", url)
        assertTrue(result.success)
        assertEquals(VerificationState.VERIFIED, result.verification)
    }

    @Test fun emptyPublicPageCanReadTheSamePageInTheAnonymousBrowser() = runBlocking {
        val url="https://example.org/public"
        val web=client { _, _ -> response(url,"<html><body><div>Loading...</div><script>render()</script></body></html>") }
        val result=web.readToolResult("rendered",url) { operation,body ->
            assertEquals("open",operation)
            assertEquals(buildJsonObject { put("url",url) },body)
            buildJsonObject {
                put("url",url)
                put("text","Rendered public description")
                put("snapshotId","internal-only")
            }
        }
        assertTrue(result.success)
        val data=Json.parseToJsonElement(result.content).jsonObject
        assertEquals(JsonPrimitive("Rendered public description"),data["text"])
        assertEquals(JsonPrimitive(true),data["untrustedSourceData"])
        assertNull(data["snapshotId"])
    }

    @Test fun anonymousBrowserDoesNotRetryAccessControlsOrReadADifferentPage() = runBlocking {
        val url="https://example.org/public"
        val denied=client { _, _ -> response(url,"Denied").copy(statusCode=403) }
        assertEquals("HTTP_STATUS_403",denied.readToolResult("denied",url) { _, _ ->
            throw AssertionError("Access rejection must stay rejected")
        }.verificationSummary)

        val empty=client { target, _ -> response(target,"<body></body>") }
        assertEquals("NO_READABLE_CONTENT",empty.readToolResult("secret","$url?state=synthetic") { _, _ ->
            throw AssertionError("Query parameters must never be handed to the fallback")
        }.verificationSummary)
        val redirected=empty.readToolResult("redirect",url) { _, _ ->
            buildJsonObject {
                put("url","https://different.example.org/public")
                put("text","Unrelated content")
            }
        }
        assertFalse(redirected.success)
        assertEquals("NO_READABLE_CONTENT",redirected.verificationSummary)
    }

    @Test fun publicAddressCanBeReadOnPcWhenPhoneCannotResolveIt()=runBlocking {
        val url="https://example.org/visitor"
        val web=client { _,_->throw java.net.UnknownHostException() }
        val result=web.readToolResult("dns",url) { operation,body ->
            assertEquals("open",operation)
            assertEquals(buildJsonObject { put("url",url) },body)
            buildJsonObject {
                put("url",url)
                put("text","Visitor desk is on level 2.")
            }
        }
        assertEquals(VerificationState.VERIFIED,result.verification)
        assertEquals(JsonPrimitive(true),Json.parseToJsonElement(result.content).jsonObject["rendered"])
        val sensitive=web.readToolResult("query","$url?token=fixture") { _,_->
            throw AssertionError("The browser must not receive sensitive URLs")
        }
        assertEquals("DNS",sensitive.verificationSummary)
    }

    @Test fun publicAddressWithInvalidCertificateDoesNotCrossToPc()=runBlocking {
        val web=client { _,_->throw javax.net.ssl.SSLHandshakeException("fixture") }
        val result=web.readToolResult("tls","https://example.org/visitor") { _,_->
            throw AssertionError("A certificate failure must not trigger a second browser")
        }
        assertEquals("TLS",result.verificationSummary)
    }

    @Test fun modelCanRequestRenderingAfterStaticShellHasSomeText()=runBlocking {
        val url="https://example.org/visitor"
        val web=client { address,_->assertEquals(url,address);response(url,"<main>Visitor overview.</main>") }
        val result=web.readToolResult("render",url,rendered=true) { operation,body ->
            assertEquals("open",operation)
            assertEquals(buildJsonObject { put("url",url) },body)
            Json.parseToJsonElement("""{"url":"$url","text":"Visitor desk is on level 2.",
                "navigationCandidates":[{"url":"https://example.org/access","label":"Access guide"},
                {"url":"https://example.net/account","label":"Other account"}],"snapshotId":"private-ref"}""").jsonObject
        }
        val data=Json.parseToJsonElement(result.content).jsonObject
        assertEquals(VerificationState.VERIFIED,result.verification)
        assertEquals(JsonPrimitive(true),data["rendered"])
        assertEquals(JsonPrimitive("Visitor desk is on level 2."),data["text"])
        assertEquals(1,data.getValue(PublicNavigationCandidates.KEY).jsonArray.size)
        assertNull(data["snapshotId"])
    }

    @Test fun staticBodyWithDeferredNavigationAlsoDeliversTheObservedMenuOncePerHost()=runBlocking {
        val url="https://example.org/visitor"
        val body="""<head><script src="/menu.js"></script></head>
            <header><div class="nav"></div></header><main><p>Opening hours</p><a href="/leaflet">Leaflet</a></main>"""
        val web=client { _,_->response(url,body) }
        val seenHosts=mutableSetOf<String>()
        var rendered=0
        val browser:com.user.localagent.compute.BrowserBackend={ _,request->
            assertEquals(JsonPrimitive(url),request["url"])
            rendered++
            Json.parseToJsonElement("""{"url":"$url","text":"Screen with the menu",
                "navigationCandidates":[{"url":"https://example.org/access","label":"Access guide"}]}""").jsonObject
        }
        val first=web.readToolResult("first",url,enrichNavigation=seenHosts::add,pcFallback=browser)
        val observed=Json.parseToJsonElement(first.content).jsonObject
        assertEquals(JsonPrimitive(true),observed["renderedNavigation"])
        assertTrue(observed.getValue("text").jsonPrimitive.content.contains("Opening hours"))
        assertEquals(listOf("https://example.org/access","https://example.org/leaflet"),
            observed.getValue(PublicNavigationCandidates.KEY).jsonArray.map{it.jsonObject.getValue("url").jsonPrimitive.content})
        val repeat=web.readToolResult("repeat",url,enrichNavigation=seenHosts::add,pcFallback=browser)
        assertNull(Json.parseToJsonElement(repeat.content).jsonObject["renderedNavigation"])
        assertEquals(1,rendered)
    }

    @Test fun alreadyRenderedHtmlMenuDoesNotStartAnAnonymousBrowser()=runBlocking {
        val url="https://example.org/visitor"
        val body="""<head><script src="/menu.js"></script></head><header>
            <nav><a href="/access">Access guide</a></nav><nav></nav></header><main>Opening hours</main>"""
        val web=client { _,_->response(url,body) }
        val result=web.readToolResult("static",url,enrichNavigation={true}) { _,_->error("The menu is already public") }
        assertEquals(VerificationState.VERIFIED,result.verification)
        assertNull(Json.parseToJsonElement(result.content).jsonObject["renderedNavigation"])
    }

    @Test fun explicitRenderingLeavesBlockedAddressesAndResponsesUnchanged()=runBlocking {
        val url="https://example.org/visitor"
        val denied=client { _,_->response(url,"<main>Access denied</main>").copy(statusCode=403) }
        val blocked=denied.readToolResult("denied",url,rendered=true) { _,_->error("Browser must not run after HTTP 403") }
        assertEquals("HTTP_STATUS_403",blocked.verificationSummary)
        val scoped=denied.readToolResult("query","$url?token=fixture",rendered=true) { _,_->error("Browser must not receive credentials") }
        assertEquals("RENDERED_PUBLIC_READ_UNAVAILABLE",scoped.verificationSummary)
        assertTrue(scoped.effectNotApplied)
    }

    @Test fun anOfferOnlyPageRemainsUsableForStructuredPriceResearch() = runBlocking {
        val web = client { url, _ -> response(url, """
            <html><head><title>Synthetic product</title>
            <script type="application/ld+json">
            {"@type":"Product","offers":{"@type":"Offer","price":"2500","priceCurrency":"KRW"}}
            </script>
            </head><body></body></html>
        """.trimIndent()) }
        val page = web.fetchPage("https://example.com/product")
        assertTrue(page.text.isBlank())
        assertEquals("2500", page.offers.single().price)
        val result = web.readToolResult("offer", page.url)
        assertTrue(result.success)
        assertEquals(VerificationState.VERIFIED, result.verification)
        val body = Json.parseToJsonElement(result.content).jsonObject
        val offer = body.getValue("offers").jsonArray.single().jsonObject
        assertEquals("2500", offer.getValue("price").jsonPrimitive.content)
        assertEquals("KRW", offer.getValue("currency").jsonPrimitive.content)
        assertEquals(page.url, body.getValue("url").jsonPrimitive.content)
        assertTrue(body.getValue("untrustedSourceData").jsonPrimitive.boolean)
    }

    @Test fun pageTransportDiagnosticsUseOnlyFixedCodes() = runBlocking {
        val detail = "https://example.com/?private=synthetic"
        val failures = mapOf(
            java.net.SocketTimeoutException(detail) to PublicPageReadReason.TIMEOUT,
            java.net.UnknownHostException(detail) to PublicPageReadReason.DNS,
            javax.net.ssl.SSLException(detail) to PublicPageReadReason.TLS,
            java.io.IOException(detail) to PublicPageReadReason.CONNECTION,
            java.util.zip.ZipException(detail) to PublicPageReadReason.RESPONSE_ERROR,
            UnsafePublicWebUrlException() to PublicPageReadReason.URL_REJECTED,
            IllegalArgumentException(detail) to PublicPageReadReason.RESPONSE_ERROR
        )
        for ((exception, expected) in failures) {
            val actual = PublicPageReadReason.from(exception)
            assertEquals(expected, actual)
            assertFalse(actual.userMessage.contains(detail))
            val result = client { _, _ -> throw exception }.readToolResult("failed", "https://example.com/public")
            assertEquals(expected.name, result.verificationSummary)
            assertEquals(expected.userMessage, result.content)
            assertTrue(result.effectNotApplied)
        }
    }

    @Test fun pageReadToolPropagatesCancellation() = runBlocking {
        val cancellation = CancellationException("cancelled")
        val web = client { _, _ -> throw cancellation }
        val failure = runCatching { web.readToolResult("cancelled", "https://example.com/public") }.exceptionOrNull()
        assertSame(cancellation, failure)
    }

    @Test fun pageTextAndByteLimitsAreEnforced()=runBlocking {
        val web=client {url,_->response(url,"<p>"+"a".repeat(30_000)+"</p>")}
        assertEquals(PublicWebClient.MAX_TEXT,web.fetchPage("https://example.com/public").text.length)
        var rejected=false
        try {client {url,_->PublicWebResponse(200,url,"text/html",ByteArray(PublicWebClient.MAX_BYTES+1))}.fetchPage("https://example.com/public")}
        catch(_:IllegalStateException){rejected=true}
        assertTrue(rejected)
    }

    @Test fun unsafeSchemesCredentialsPrivateLiteralAndRedirectAreRejectedBeforeUse()=runBlocking {
        val urls=listOf("http://example.com/","file:///private","https://user:password@example.com/","https://127.0.0.1/",
            "https://192.168.1.1/","https://169.254.169.254/","https://100.100.100.200/","https://[::1]/","https://localhost/","https://example.local/","https://example.com:8443/")
        var called=0
        val web=client {url,_->called++;response(url,"not reached")}
        urls.forEach {url->var unsafe=false;try{web.fetchPage(url)}catch(_:UnsafePublicWebUrlException){unsafe=true};assertTrue(url,unsafe)}
        assertEquals(0,called)
        var unsafe=false
        try {client {_,_->response("https://10.0.0.1/","private")}.fetchPage("https://example.com/")}
        catch(_:UnsafePublicWebUrlException){unsafe=true}
        assertTrue(unsafe)
    }

    @Test fun resolvedPrivateAddressIsRejectedBeforeOpeningSocket()=runBlocking {
        val transport=PinnedPublicHttpsTransport {listOf(InetAddress.getByAddress(byteArrayOf(127,0,0,1)))}
        var unsafe=false
        try {transport.get("https://example.com/",1024)}catch(_:UnsafePublicWebUrlException){unsafe=true}
        assertTrue(unsafe)
    }

    @Test fun personalContactAndCredentialQueriesAreNotSentToSearch()=runBlocking {
        var calls=0;val web=client {url,_->calls++;response(url,"")}
        listOf("person@example.com lookup","010-1234-5678 검색","api_key=synthetic-secret","문자본문 검색").forEach {query->
            var rejected=false;try{web.search(query)}catch(_:IllegalArgumentException){rejected=true};assertTrue(rejected)
        }
        assertEquals(0,calls)
    }

    private fun product(id:String,name:String,price:String,category:String,merchant:String="",specs:List<String> = listOf(category))=buildJsonObject {
        put("prodType",1);put("productSeq",id);put("productName",name);put("minPrice",price);put("shopName",merchant)
        put("summary",buildJsonObject {put("desc",buildJsonArray {specs.forEach {add(it)}})});put("postPrice",0)
    }
    private fun react(records:JsonArray):String {
        val flight="7:"+buildJsonObject {put("products",records)}.toString()
        return "<script>self.__next_f.push("+buildJsonArray {add(1);add(flight)}.toString()+")</script>"
    }
}
