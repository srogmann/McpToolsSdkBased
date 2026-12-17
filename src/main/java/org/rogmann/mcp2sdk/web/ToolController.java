package org.rogmann.mcp2sdk.web;

import org.rogmann.mcp2sdk.ToolRegistry;
import org.rogmann.mcp2sdk.ToolSpecWithState;
import org.rogmann.mcp2sdk.tools.JavaScriptTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Map;

/**
 * Controller for the Tool Management Web UI.
 * <p>
 * Two switch levels on one page: whole MCP tools ({@link ToolRegistry}) and, below them, the
 * modules of the {@code javascript} tool ({@link JavaScriptTool#moduleListing()}). The second
 * level is not a tool toggle: a JS module is bound per script call, so switching one off changes
 * what the next script may use, while the tool itself stays active.
 * </p>
 */
@Controller
@RequestMapping("/tools")
public class ToolController {

     private static final Logger LOG = LoggerFactory.getLogger(ToolController.class);

    private final ToolRegistry toolRegistry;

    public ToolController(ToolRegistry toolRegistry) {
        this.toolRegistry = toolRegistry;
    }

    /**
     * Displays the tool table and the table of the JS modules of the javascript tool.
     * <p>
     * The module list shows only what is switchable here: a module the configuration switched off
     * (e.g. {@code -Dmcp2sdk.module.git.enabled=false}) is absent, not "off".
     * </p>
     */
    @GetMapping
    public String listTools(Model model) {
        Map<String, ToolSpecWithState> tools = toolRegistry.getMapTools();
        model.addAttribute("tools", tools);
        model.addAttribute("jsModules", JavaScriptTool.moduleListing());
        return "tools";
    }

    /**
     * Toggles the active state of a tool.
     */
    @PostMapping("/toggle")
    public String toggleTool(@RequestParam String name) {
        LOG.info("Toggling tool: {}", name);
        toolRegistry.toggle(name);
        return "redirect:/tools";
    }

    /**
     * Switches a module of the {@code javascript} tool on or off.
     * <p>
     * The switch is process-wide (one {@code javascript} tool, one sandbox policy) and takes
     * effect from the next tool call. A name that is not switchable - or a module the
     * configuration denies, which the table does not offer - is answered as a message on the page
     * instead of a redirect that looks like success.
     * </p>
     * @param name the namespace ({@code fs}) or {@code "shipped"} for the shipped block
     * @param redirectAttributes the flash attributes of the redirect
     * @return the redirect to the tool page
     */
    @PostMapping("/module/toggle")
    public String toggleJsModule(@RequestParam String name, RedirectAttributes redirectAttributes) {
        LOG.info("Toggling JS module: {}", name);
        try {
            boolean enabled = !JavaScriptTool.isModuleEnabled(name);
            if (!JavaScriptTool.setModuleEnabled(name, enabled)) {
                redirectAttributes.addFlashAttribute("moduleMessage",
                        "The JS module '" + name + "' already was " + (enabled ? "on" : "off") + ".");
            }
        } catch (IllegalArgumentException e) {
            LOG.warn("Cannot toggle JS module '{}': {}", name, e.getMessage());
            redirectAttributes.addFlashAttribute("moduleMessage", e.getMessage());
        }
        return "redirect:/tools";
    }
}
