package campfire

class UrlMappings {
    static mappings = {
        "/"(controller: "campfire", action: "page")
        "/$path**"(controller: "campfire", action: "page")
        // The error dispatch must not re-enter the engine. An unknown path already
        // falls through CampfireController, which answers 404 itself.
        "500"(view: "/error")
    }
}
