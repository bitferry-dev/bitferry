package org.bitferry.gui;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.VPos;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.SVGPath;
import javafx.scene.text.*;
import javafx.stage.Window;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/// Unified rich-text alert builder for dialogs with structured details,
/// paths, volume tags, or multi-line previews. Uses the same theme-aware
/// palette as the tables ([TasksController.EndpointTableCell] and
/// [TasksController#statusColor]) while preserving [Alert] semantics and
/// test prompter hooks.
final class MessageDialog {

  private static final double CONTENT_PREF_WIDTH = 460;
  private static final double PREVIEW_MAX_HEIGHT = 220;

  private MessageDialog() {}

  static Builder create(Alert.AlertType type, String title) {
    return new Builder(type, title);
  }

  static Color mutedColor() {
    return Themes.isDark() ? AnsiParser.DARK_DIM_FG : AnsiParser.DIM_FG;
  }

  static Color warningColor() {
    return Themes.isDark() ? AnsiParser.DARK_YELLOW : AnsiParser.YELLOW;
  }

  static final class SpanBuilder {
    private final List<Node> nodes = new ArrayList<>();
    private final StringBuilder plain = new StringBuilder();
    private boolean hasBadge;

    SpanBuilder text(String value) {
      return append(value, TasksController.EndpointTableCell.pathColor(false), FontWeight.NORMAL, false);
    }

    SpanBuilder bold(String value) {
      return append(value, TasksController.EndpointTableCell.pathColor(false), FontWeight.BOLD, false);
    }

    SpanBuilder muted(String value) {
      return append(value, mutedColor(), FontWeight.NORMAL, false);
    }

    SpanBuilder volumeTag(String tag) {
      return append(tag, TasksController.EndpointTableCell.tagColor(false, false), FontWeight.SEMI_BOLD, false);
    }

    SpanBuilder staleTag(String tag) {
      return append(tag, TasksController.EndpointTableCell.tagColor(true, false), FontWeight.SEMI_BOLD, false);
    }

    SpanBuilder path(Path path) {
      return path(path != null ? path.toString() : "");
    }

    SpanBuilder path(String path) {
      return append(path, TasksController.EndpointTableCell.pathColor(false), FontWeight.NORMAL, true);
    }

    SpanBuilder mono(String value) {
      return append(value, TasksController.EndpointTableCell.pathColor(false), FontWeight.NORMAL, true);
    }

    SpanBuilder ok(String value) {
      return append(value, TasksController.statusColor(true, false), FontWeight.SEMI_BOLD, false);
    }

    SpanBuilder danger(String value) {
      return append(value, TasksController.statusColor(false, false), FontWeight.SEMI_BOLD, false);
    }

    SpanBuilder warning(String value) {
      return append(value, warningColor(), FontWeight.SEMI_BOLD, false);
    }

    SpanBuilder button(String label, Icons.Symbol symbol) {
      if (label == null || label.isEmpty()) return this;
      Label lbl = new Label(label);
      Color fg = TasksController.EndpointTableCell.pathColor(false);
      lbl.setTextFill(fg);
      // Report the label's baseline so TextFlow aligns the badge text baseline
      // with surrounding prose across any OS, DPI, or font size.
      HBox badge = new HBox(4) {
        @Override
        public double getBaselineOffset() {
          double b = lbl.getBaselineOffset();
          return b == BASELINE_OFFSET_SAME_AS_HEIGHT
            ? super.getBaselineOffset()
            : lbl.getLayoutY() + b;
        }
      };
      badge.getStyleClass().add("dialog-button-ref");
      badge.setAlignment(Pos.CENTER);
      badge.setMinHeight(Region.USE_PREF_SIZE);
      badge.setMaxHeight(Region.USE_PREF_SIZE);
      if (symbol != null) {
        SVGPath svg = Icons.icon(symbol);
        svg.setFill(fg);
        svg.setScaleX(0.80);
        svg.setScaleY(0.80);
        badge.getChildren().add(new Group(svg));
      }
      badge.getChildren().add(lbl);
      hasBadge = true;
      nodes.add(badge);
      plain.append(label);
      return this;
    }

    private SpanBuilder append(String value, Color color, FontWeight weight, boolean monospace) {
      if (value == null || value.isEmpty()) return this;
      Text t = new Text(value);
      t.setFill(color);
      Font base = Font.getDefault();
      if (monospace) {
        t.setFont(Font.font("Monospace", weight, base.getSize()));
      } else if (weight != FontWeight.NORMAL) {
        t.setFont(Font.font(base.getFamily(), weight, base.getSize()));
      }
      nodes.add(t);
      plain.append(value);
      return this;
    }

    TextFlow toTextFlow() {
      TextFlow flow = new TextFlow();
      flow.getChildren().setAll(nodes);
      flow.setMaxWidth(Double.MAX_VALUE);
      if (hasBadge) flow.setLineSpacing(3);
      return flow;
    }

    String plainText() {
      return plain.toString();
    }
  }

  static final class DetailBuilder {
    private final GridPane grid = new GridPane();
    private final StringBuilder plain = new StringBuilder();
    private int rowIndex;

    DetailBuilder() {
      grid.getStyleClass().add("dialog-detail-card");
      grid.setHgap(12);
      grid.setVgap(6);
      ColumnConstraints labelCol = new ColumnConstraints();
      labelCol.setMinWidth(Region.USE_PREF_SIZE);
      ColumnConstraints valueCol = new ColumnConstraints();
      valueCol.setHgrow(Priority.ALWAYS);
      grid.getColumnConstraints().addAll(labelCol, valueCol);
    }

    DetailBuilder row(String label, String value) {
      return row(label, s -> s.text(value));
    }

    DetailBuilder row(String label, Consumer<SpanBuilder> valueBuilder) {
      Label key = new Label(label);
      key.setTextFill(mutedColor());
      key.setMinWidth(Region.USE_PREF_SIZE);
      GridPane.setValignment(key, VPos.TOP);

      SpanBuilder spans = new SpanBuilder();
      valueBuilder.accept(spans);
      TextFlow flow = spans.toTextFlow();
      flow.setMaxWidth(Double.MAX_VALUE);
      GridPane.setHgrow(flow, Priority.ALWAYS);

      grid.add(key, 0, rowIndex);
      grid.add(flow, 1, rowIndex);
      rowIndex++;

      if (!plain.isEmpty()) plain.append('\n');
      plain.append(label).append(": ").append(spans.plainText());
      return this;
    }

    GridPane node() {
      return grid;
    }

    String plainText() {
      return plain.toString();
    }
  }

  static final class Builder {
    private final Alert.AlertType type;
    private final String title;
    private String header;
    private Window owner;
    private ButtonType[] buttons = new ButtonType[]{ButtonType.OK};
    private ButtonType defaultButton;
    private final VBox content = new VBox(10);
    private final StringBuilder plain = new StringBuilder();
    private Node detailNode;
    private boolean hasPreview;

    Builder(Alert.AlertType type, String title) {
      this.type = type;
      this.title = title;
      content.setMinWidth(260);
      content.setPrefWidth(CONTENT_PREF_WIDTH);
      content.setMaxWidth(Double.MAX_VALUE);
      content.setMinHeight(Region.USE_PREF_SIZE);
    }

    Builder header(String header) {
      this.header = header;
      return this;
    }

    Builder owner(Window owner) {
      this.owner = owner;
      return this;
    }

    Builder owner(AppContext context) {
      if (context != null) this.owner = context.ownerWindow;
      return this;
    }

    Builder buttons(ButtonType... buttons) {
      if (buttons != null && buttons.length > 0) this.buttons = buttons;
      return this;
    }

    Builder defaultButton(ButtonType button) {
      this.defaultButton = button;
      return this;
    }

    Builder paragraph(String text) {
      return paragraph(s -> s.text(text));
    }

    Builder paragraph(Consumer<SpanBuilder> spanBuilder) {
      SpanBuilder spans = new SpanBuilder();
      spanBuilder.accept(spans);
      content.getChildren().add(spans.toTextFlow());
      appendPlain(spans.plainText());
      return this;
    }

    Builder detail(Consumer<DetailBuilder> detailBuilder) {
      DetailBuilder details = new DetailBuilder();
      detailBuilder.accept(details);
      if (details.rowIndex > 0) {
        detailNode = details.node();
        content.getChildren().add(detailNode);
        appendPlain(details.plainText());
      }
      return this;
    }

    Builder preview(String label, List<String> lines, String emptyFallback) {
      VBox block = new VBox(4);
      if (label != null && !label.isEmpty()) {
        Label heading = new Label(label);
        heading.setTextFill(mutedColor());
        block.getChildren().add(heading);
        appendPlain(label);
      }

      SpanBuilder spans = new SpanBuilder();
      if (lines == null || lines.isEmpty()) {
        spans.muted(emptyFallback != null ? emptyFallback : "(empty)");
      } else {
        for (int i = 0; i < lines.size(); i++) {
          if (i > 0) spans.mono("\n");
          spans.mono(lines.get(i));
        }
      }
      TextFlow flow = spans.toTextFlow();
      flow.setPadding(new Insets(8, 10, 8, 10));

      ScrollPane scroller = new ScrollPane(flow);
      scroller.getStyleClass().add("dialog-preview");
      scroller.setFitToWidth(true);
      scroller.setMaxWidth(Double.MAX_VALUE);
      scroller.setMaxHeight(Double.MAX_VALUE);
      scroller.setPrefViewportHeight(Math.min(PREVIEW_MAX_HEIGHT,
        Math.max(48, (lines == null || lines.isEmpty() ? 1 : Math.min(lines.size(), 10)) * 20 + 16)));
      VBox.setVgrow(scroller, Priority.ALWAYS);
      VBox.setVgrow(block, Priority.ALWAYS);
      hasPreview = true;
      block.getChildren().add(scroller);
      content.getChildren().add(block);
      appendPlain(spans.plainText());
      return this;
    }

    Builder prompt(String text) {
      return paragraph(s -> s.bold(text));
    }

    private void appendPlain(String text) {
      if (text == null || text.isEmpty()) return;
      if (!plain.isEmpty()) plain.append("\n\n");
      plain.append(text);
    }

    Alert build() {
      Alert alert = new Alert(type, plain.toString(), buttons);
      alert.setTitle(title);
      alert.setHeaderText(header);
      alert.setResizable(true);
      if (owner != null) alert.initOwner(owner);
      alert.getDialogPane().getStyleClass().add("rich-message-dialog");
      alert.getDialogPane().setMinWidth(Region.USE_PREF_SIZE);
      if (defaultButton != null) {
        for (ButtonType bt : buttons) {
          if (alert.getDialogPane().lookupButton(bt) instanceof Button b) {
            b.setDefaultButton(bt.equals(defaultButton));
          }
        }
      }
      Dialogs.centerOnScreen(alert, owner);
      content.setMaxHeight(hasPreview ? Double.MAX_VALUE : Region.USE_PREF_SIZE);
      if (header == null) {
        // Resolve the AlertType graphic from CSS first, then move it into an HBox
        // so it stays vertically centered against the interior content at any window size.
        alert.getDialogPane().applyCss();
        Node graphic = alert.getDialogPane().getGraphic();
        if (graphic != null) {
          alert.getDialogPane().setGraphic(null);
          alert.getDialogPane().setStyle("-fx-graphic: null;");
          if (detailNode != null) {
            GridPane grid = new GridPane();
            grid.setHgap(16);
            grid.setVgap(10);
            grid.setPadding(new Insets(14, 18, 10, 18));
            grid.setMinWidth(260);
            grid.setPrefWidth(CONTENT_PREF_WIDTH + 64);
            grid.setMaxWidth(Double.MAX_VALUE);
            grid.setMaxHeight(hasPreview ? Double.MAX_VALUE : Region.USE_PREF_SIZE);
            ColumnConstraints iconCol = new ColumnConstraints();
            iconCol.setMinWidth(Region.USE_PREF_SIZE);
            ColumnConstraints bodyCol = new ColumnConstraints();
            bodyCol.setHgrow(Priority.ALWAYS);
            grid.getColumnConstraints().addAll(iconCol, bodyCol);
            List<Node> items = new ArrayList<>(content.getChildren());
            for (int r = 0; r < items.size(); r++) {
              Node item = items.get(r);
              GridPane.setHgrow(item, Priority.ALWAYS);
              grid.add(item, 1, r);
              if (item == detailNode) {
                grid.add(graphic, 0, r);
                GridPane.setValignment(graphic, VPos.CENTER);
              }
            }
            VBox wrapper = new VBox(grid);
            wrapper.setAlignment(Pos.CENTER_LEFT);
            wrapper.setMaxWidth(Double.MAX_VALUE);
            wrapper.setMaxHeight(Double.MAX_VALUE);
            VBox.setVgrow(grid, hasPreview ? Priority.ALWAYS : Priority.NEVER);
            alert.getDialogPane().setContent(wrapper);
          } else {
            HBox outer = new HBox(16, graphic, content);
            outer.setAlignment(Pos.CENTER_LEFT);
            outer.setPadding(new Insets(14, 18, 10, 18));
            outer.setMaxWidth(Double.MAX_VALUE);
            outer.setMaxHeight(Double.MAX_VALUE);
            HBox.setHgrow(content, Priority.ALWAYS);
            alert.getDialogPane().setContent(outer);
          }
        } else {
          content.setPadding(new Insets(14, 18, 10, 18));
          alert.getDialogPane().setContent(content);
        }
      } else {
        content.setPadding(new Insets(12, 18, 10, 18));
        alert.getDialogPane().setContent(content);
      }
      return alert;
    }

    Optional<ButtonType> showAndWait(java.util.function.Function<Alert, Optional<ButtonType>> prompter) {
      return prompter.apply(build());
    }

    void show(java.util.function.Consumer<Alert> sink) {
      sink.accept(build());
    }
  }
}
