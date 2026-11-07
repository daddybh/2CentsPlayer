import XCTest

final class ListeningFlowTests: XCTestCase {
    override func setUpWithError() throws { continueAfterFailure = false }

    func testExactArtistSearchAndCompactPlayerNavigation() {
        let app = XCUIApplication()
        app.launchArguments = ["--ui-testing", "--reset-library"]
        app.launch()
        app.tabBars.buttons["搜索"].tap()
        let search = app.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 5))
        search.tap(); search.typeText("2Cents Studio")
        let card = app.staticTexts["查看热门歌曲"]
        XCTAssertTrue(card.waitForExistence(timeout: 5)); card.tap()
        XCTAssertTrue(app.buttons["播放全部"].waitForExistence(timeout: 5))
        app.buttons["播放全部"].tap()
        XCTAssertTrue(app.buttons["miniPlayer"].waitForExistence(timeout: 5))
        app.buttons["miniPlayer"].tap()
        let queue = app.buttons["队列"]
        XCTAssertTrue(queue.waitForExistence(timeout: 5))
        XCTAssertTrue(queue.isHittable)
        XCTAssertLessThanOrEqual(queue.frame.maxY, app.windows.firstMatch.frame.maxY)
        XCTAssertFalse(app.staticTexts["为什么是这首歌"].exists)
        app.buttons["2Cents Studio"].firstMatch.tap()
        XCTAssertTrue(app.buttons["播放全部"].waitForExistence(timeout: 5))
    }

    func testSearchPlayFavoriteLyricsQueueAndRestore() {
        let app = XCUIApplication()
        app.launchArguments = ["--ui-testing", "--reset-library"]
        app.launch()
        app.tabBars.buttons["搜索"].tap()
        let search = app.searchFields.firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 5))
        search.tap(); search.typeText("music")
        let play = app.buttons["播放 午后旋律，2Cents Studio"]
        XCTAssertTrue(play.waitForExistence(timeout: 5))
        app.buttons["收藏 午后旋律"].tap()
        play.tap()
        let mini = app.buttons["miniPlayer"]
        XCTAssertTrue(mini.waitForExistence(timeout: 5))
        app.tabBars.buttons["音乐库"].tap()
        XCTAssertTrue(app.buttons["取消收藏 午后旋律"].waitForExistence(timeout: 5))
        mini.tap()
        XCTAssertTrue(app.buttons["mainPlayPause"].waitForExistence(timeout: 5))
        app.buttons["歌词"].tap()
        XCTAssertTrue(app.buttons["给生活，一点旋律，跳到 0:00"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["lyricsPlayPause"].exists)
        app.buttons["lyricsPlayPause"].tap()
        app.buttons["reloadLyrics"].tap()
        XCTAssertTrue(app.buttons["给生活，一点旋律，跳到 0:00"].waitForExistence(timeout: 5))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.buttons["队列"].tap()
        XCTAssertTrue(app.buttons["播放 夜色漫步，Listening Room"].waitForExistence(timeout: 5))
        app.buttons.matching(identifier: "播放 夜色漫步，Listening Room").allElementsBoundByIndex.first(where: { $0.isHittable })!.tap()
        app.buttons["完成"].tap()
        app.buttons["收起"].tap()
        app.terminate()
        app.launchArguments = ["--ui-testing"]
        app.launch()
        XCTAssertTrue(app.buttons["miniPlayer"].waitForExistence(timeout: 5))
        app.tabBars.buttons["音乐库"].tap()
        XCTAssertTrue(app.buttons["取消收藏 午后旋律"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["随机播放"].exists)
    }

    func testPopularArtistsAndPlayback() {
        let app = XCUIApplication()
        app.launchArguments = ["--ui-testing", "--reset-library"]
        app.launch()
        app.tabBars.buttons["发现"].tap()
        app.segmentedControls.buttons["歌手"].tap()
        let artist = app.staticTexts["2Cents Studio"]
        XCTAssertTrue(artist.waitForExistence(timeout: 5))
        artist.tap()
        XCTAssertTrue(app.staticTexts["热门歌手第 1 位 · 网易云"].waitForExistence(timeout: 5))
        app.buttons["播放全部"].tap()
        XCTAssertTrue(app.buttons["miniPlayer"].waitForExistence(timeout: 5))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.segmentedControls.buttons["榜单"].tap()
        XCTAssertTrue(app.staticTexts["听音室热歌榜"].waitForExistence(timeout: 5))
    }

    func testChartAndSettingsNavigation() {
        let app = XCUIApplication()
        app.launchArguments = ["--ui-testing", "--reset-library"]
        app.launch()
        app.tabBars.buttons["发现"].tap()
        let chart = app.staticTexts["听音室热歌榜"]
        XCTAssertTrue(chart.waitForExistence(timeout: 5))
        chart.tap()
        XCTAssertTrue(app.buttons["播放全部"].waitForExistence(timeout: 5))
        app.buttons["播放全部"].tap()
        XCTAssertTrue(app.buttons["miniPlayer"].waitForExistence(timeout: 5))
        app.tabBars.buttons["首页"].tap()
        app.buttons["设置"].tap()
        XCTAssertTrue(app.textFields["推荐服务地址"].waitForExistence(timeout: 5))
        app.buttons["取消"].tap()
    }
}
