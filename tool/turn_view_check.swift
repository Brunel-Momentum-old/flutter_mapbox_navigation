// Checks the rules of the bird's-eye view at a turn (ios/Classes/TurnView.swift).
// Run with tool/check_turn_view.sh. Android's TurnView.kt is the same
// rules line for line; a change to one is a change to both.
import Foundation

var failures = 0
func expect(_ what: String, _ ok: Bool) {
    if !ok { failures += 1; print("FAIL  \(what)") }
}

@main
struct Check {
    static func main() {
        // What counts as a turn.
        expect("turn right", TurnView.needsChoice(type: "turn", modifier: "right"))
        expect("slight turn", TurnView.needsChoice(type: "turn", modifier: "slight left"))
        expect("turn straight is not", !TurnView.needsChoice(type: "turn", modifier: "straight"))
        expect("fork", TurnView.needsChoice(type: "fork", modifier: "slight left"))
        expect("off ramp", TurnView.needsChoice(type: "off ramp", modifier: "slight right"))
        expect("on ramp", TurnView.needsChoice(type: "on ramp", modifier: "slight right"))
        expect("roundabout", TurnView.needsChoice(type: "roundabout", modifier: nil))
        expect("end of road", TurnView.needsChoice(type: "end of road", modifier: "left"))
        expect("continue straight is not", !TurnView.needsChoice(type: "continue", modifier: "straight"))
        expect("continue left", TurnView.needsChoice(type: "continue", modifier: "left"))
        expect("new name is not", !TurnView.needsChoice(type: "new name", modifier: "slight right"))
        expect("merge is not", !TurnView.needsChoice(type: "merge", modifier: "slight left"))
        expect("depart is not", !TurnView.needsChoice(type: "depart", modifier: "right"))
        expect("arrive is not", !TurnView.needsChoice(type: "arrive", modifier: "left"))
        expect("nothing is not", !TurnView.needsChoice(type: nil, modifier: nil))

        // How far out: 300 m of road, whatever the speed.
        expect("300 m", TurnView.triggerMetres == 300)

        func next(_ state: TurnView.State, step: Int = 1, choice: Bool = true, to: Double?,
                  into: Double = 500) -> TurnView.State {
            TurnView.next(state, stepKey: step, needsChoice: choice, distanceToManeuver: to,
                          distanceIntoStep: into)
        }
        let tilted = TurnView.State()
        expect("301 m from the turn: tilted", !next(tilted, to: 301).topDown)
        expect("300 m from the turn: up", next(tilted, to: 300).topDown)
        expect("299 m from the turn: up", next(tilted, to: 299).topDown)
        expect("a long way off: tilted", !next(tilted, to: 2_000).topDown)
        expect("already at the turn when guidance starts: up", next(tilted, to: 5).topDown)
        expect("a straight-on step: tilted", !next(tilted, choice: false, to: 50).topDown)
        expect("no distance: tilted", !next(tilted, to: nil).topDown)
        expect("an endless distance: tilted", !next(tilted, to: .infinity).topDown)
        expect("a distance that is not a number: tilted", !next(tilted, to: .nan).topDown)

        // Driving in a metre at a time from 700 m: it comes up at 300 m.
        // Speed is not an input any more, so crawling and a motorway are
        // the same drive.
        var view = tilted
        var cameUpAt: Double?
        for distance in stride(from: 700.0, through: 0, by: -1) {
            view = next(view, to: distance)
            if view.topDown { cameUpAt = distance; break }
        }
        expect("comes up at 300 m", cameUpAt == 300)

        // Driving in: up at 300 m and up the whole way to the turn.
        var drive = tilted
        var dropped = false
        for distance in stride(from: 300.0, through: 0, by: -10) {
            drive = next(drive, to: distance)
            if !drive.topDown { dropped = true }
        }
        expect("stays up from 300 m to the turn", !dropped && drive.topDown)

        var up = next(tilted, to: 300)
        up = next(up, to: 200)
        expect("closing in keeps it up", up.topDown)
        // A fix that jumps back does not take it away, even past 300 m.
        up = next(up, to: 330)
        expect("jitter back past 300 m keeps it up", up.topDown)
        // A new route that puts the turn far off does.
        expect("turn moved away: down", !next(up, to: 300 + 61).topDown)
        expect("within the slack: still up", next(up, to: 300 + 60).topDown)

        // Hovering at 300 m: one way in, no flapping.
        var hover = tilted
        var changes = 0
        for distance in [302.0, 301.0, 300.0, 301.0, 299.5, 300.5, 298.0] {
            let was = hover.topDown
            hover = next(hover, to: distance)
            if hover.topDown != was { changes += 1 }
        }
        expect("hovering at 300 m changes once", changes == 1 && hover.topDown)

        // Through the turn: held, then back. The next turn is 900 m off.
        let through = next(up, step: 2, choice: true, to: 900, into: 5)
        expect("just past the turn: held", through.topDown)
        expect("still held at 39 m", next(through, step: 2, to: 866, into: 39).topDown)
        expect("back to tilted at 40 m", !next(through, step: 2, to: 865, into: 40).topDown)
        // The next turn follows at once (inside 300 m): stays up, and for
        // the new turn.
        let chained = next(up, step: 2, to: 90, into: 5)
        expect("a turn 299 m after a turn: stays up", next(up, step: 2, to: 299, into: 5).topDown)
        expect("turn straight after a turn: stays up", chained.topDown && chained.stepKey == 2)
        expect("and through the hold", next(chained, step: 2, to: 45, into: 50).topDown)
        // Off the route.
        expect("off route: down", !next(up, choice: false, to: 100, into: .infinity).topDown)

        // The zoom.
        let lat = 43.65
        let straight = [(ahead: 300.0, side: 0.0), (ahead: 360.0, side: 0.0)]
        let far = TurnView.fitZoom(points: straight, aheadPoints: 430, halfWidthPoints: 180, latitude: lat)
        expect("300 m out: about zoom 15.8, above the floor", far > 15.4 && far < 16.1 && far > TurnView.minZoom)
        let near = TurnView.fitZoom(points: [(ahead: 30.0, side: 0.0), (ahead: 30.0, side: 60.0)],
                                    aheadPoints: 430, halfWidthPoints: 180, latitude: lat)
        expect("at the turn: closer, the side street in view", near > far && near < TurnView.maxZoom)
        expect("crawling up to it: no closer than the limit",
               TurnView.fitZoom(points: [(ahead: 4.0, side: 0.0)], aheadPoints: 430, halfWidthPoints: 180, latitude: lat) == TurnView.maxZoom)
        expect("a long way off: no further out than the limit",
               TurnView.fitZoom(points: [(ahead: 5000.0, side: 0.0)], aheadPoints: 430, halfWidthPoints: 180, latitude: lat) == TurnView.minZoom)
        expect("nothing to fit", TurnView.fitZoom(points: [], aheadPoints: 430, halfWidthPoints: 180, latitude: lat) == TurnView.maxZoom)

        // The ease.
        expect("step up", TurnView.step(from: 0, to: 45, most: 25) == 25)
        expect("step down", TurnView.step(from: 45, to: 0, most: 25) == 20)
        expect("step lands", TurnView.step(from: 20, to: 0, most: 25) == 0)

        print(failures == 0 ? "turn view: all checks pass" : "turn view: \(failures) failed")
        exit(failures == 0 ? 0 : 1)
    }
}
