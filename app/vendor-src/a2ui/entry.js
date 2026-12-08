// The A2UI web renderer (protocol v1.0), Lit and Zod, exposed on window.A2UI so the app's plain scripts
// (static/a2ui-catalog.js) can use them without a build step. Rebuild with ./build.sh after changing versions.
import { MessageProcessor, Catalog } from '@a2ui/web_core';
import { CommonSchemas } from '@a2ui/web_core/v1_0';
import { basicCatalog, setMarkdownRenderer } from '@a2ui/web_core/catalogs/basic/v1';
import { A2uiSurface, A2uiLitElement } from '@a2ui/lit';
import { html, css, nothing, LitElement } from 'lit';
import { z } from 'zod';

window.A2UI = {
  MessageProcessor, Catalog, CommonSchemas, basicCatalog, setMarkdownRenderer,
  A2uiSurface, A2uiLitElement, html, css, nothing, LitElement, z,
  version: '__A2UI_VERSION__'
};
