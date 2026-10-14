package campfire

class CampfireController {
    CampfireEngine campfireEngine

    def page() {
        if (!campfireEngine.handle(request, response)) {
            render status: 404, text: "Not found", contentType: "text/plain"
            return
        }
        def webRequest = org.grails.web.util.WebUtils.retrieveGrailsWebRequest()
        if (webRequest != null) {
            webRequest.renderView = false
        }
    }
}
