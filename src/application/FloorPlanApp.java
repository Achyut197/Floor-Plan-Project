package application;

import javafx.application.Application;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.geometry.Point2D;
import javafx.scene.*;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.*;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.Box;
import javafx.scene.shape.CullFace;
import javafx.scene.text.Font;
import javafx.scene.transform.Rotate;
import javafx.stage.Stage;

import java.util.*;
import java.util.stream.Collectors;

/**
 * FloorPlanApp
 *
 * Floor Plan Module code:
 * - draw walls with snapping
 * - edit endpoints
 * - place openings (doors/windows)
 * - store wall metadata
 * - simple room detection
 * - simple 3D extrusion visualization
 *
 */
public class FloorPlanApp extends Application {

    // === Configuration ===
    static final double GRID_SIZE = 20.0;
    static final double DEFAULT_WALL_THICKNESS = 0.2;
    static final double DEFAULT_WALL_HEIGHT = 3.0; 
    static final double PIXELS_PER_METER = 50; 

    // === Model ===
    static class Wall {
        UUID id = UUID.randomUUID();
        DoubleProperty x1 = new SimpleDoubleProperty();
        DoubleProperty y1 = new SimpleDoubleProperty();
        DoubleProperty x2 = new SimpleDoubleProperty();
        DoubleProperty y2 = new SimpleDoubleProperty();
        double thickness = DEFAULT_WALL_THICKNESS; // meters
        double height = DEFAULT_WALL_HEIGHT; // meters
        List<Opening> openings = new ArrayList<>(); // openings along this wall

        Wall(double x1, double y1, double x2, double y2) {
            this.x1.set(x1); this.y1.set(y1); this.x2.set(x2); this.y2.set(y2);
        }

        Point2D start() { return new Point2D(x1.get(), y1.get()); }
        Point2D end()   { return new Point2D(x2.get(), y2.get()); }

        double length() {
            return start().distance(end()); // in pixels; convert to meters when needed
        }

        // get projection distance (pixels) from start to projected click
        double projectionDistance(Point2D click) {
            Point2D a = start(), b = end();
            Point2D ab = b.subtract(a);
            double ab2 = ab.dotProduct(ab);
            if (ab2 == 0) return 0;
            double t = click.subtract(a).dotProduct(ab) / ab2;
            t = Math.max(0, Math.min(1, t));
            Point2D proj = a.add(ab.multiply(t));
            return proj.distance(a);
        }

        // get unit direction vector from start to end
        Point2D dir() {
            Point2D d = end().subtract(start());
            double len = d.magnitude();
            if (len == 0) return new Point2D(0,0);
            return d.normalize();
        }

        // add opening at distanceFromStart (pixels)
        boolean addOpening(Opening op) {
            double wallLen = length();
            if (op.distanceFromStart < 0 || op.distanceFromStart + op.widthPx > wallLen) return false;
            for (Opening other : openings) {
                double a1 = other.distanceFromStart;
                double b1 = other.distanceFromStart + other.widthPx;
                double a2 = op.distanceFromStart;
                double b2 = op.distanceFromStart + op.widthPx;
                if (Math.max(a1,a2) < Math.min(b1,b2)) return false; // overlap
            }
            openings.add(op);
            openings.sort(Comparator.comparingDouble(o -> o.distanceFromStart));
            return true;
        }

        // split wall into segments that exclude openings (for 3D boxes)
        List<Segment> segmentsExcludingOpenings() {
            double L = length();
            List<Segment> segments = new ArrayList<>();
            double cur = 0;
            for (Opening op : openings) {
                if (op.distanceFromStart > cur) {
                    segments.add(new Segment(cur, op.distanceFromStart));
                }
                cur = Math.max(cur, op.distanceFromStart + op.widthPx);
            }
            if (cur < L) segments.add(new Segment(cur, L));
            return segments;
        }

        static class Segment {
            double from, to; // distances along wall in pixels
            Segment(double f, double t){this.from=f;this.to=t;}
            double length(){return to-from;}
        }
    }

    static class Opening {
        enum Type { DOOR, WINDOW }
        Type type;
        double widthMeters;
        double heightMeters;
        double distanceFromStart; // pixels from wall start
        double widthPx; // cached px width

        Opening(Type type, double widthMeters, double heightMeters, double distanceFromStart, double scale) {
            this.type = type;
            this.widthMeters = widthMeters;
            this.heightMeters = heightMeters;
            this.distanceFromStart = distanceFromStart;
            this.widthPx = widthMeters * scale;
        }
    }

    static class FloorPlanModel {
        List<Wall> walls = new ArrayList<>();
    }

    // === UI & App State ===
    private enum Mode { SELECT, DRAW_WALL, PLACE_OPENING }
    private ModeProperty modeProp = new ModeProperty(Mode.DRAW_WALL);

    static class ModeProperty extends SimpleObjectProperty<Mode> {
        ModeProperty(Mode m) { super(m); }
    }

    private FloorPlanModel model = new FloorPlanModel();
    private Canvas canvas;
    private GraphicsContext gc;
    private final DoubleProperty zoom = new SimpleDoubleProperty(1.0);
    private final ObjectProperty<Wall> selectedWall = new SimpleObjectProperty<>(null);

    // For drawing walls
    private Point2D tempStart = null;

    // For dragging endpoints
    private boolean draggingEndpoint = false;
    private Wall draggingWall = null;
    private boolean draggingStartEndpoint = false;

    // 3D view
    private SubScene sub3D;
    private Group threeRoot = new Group();

    @Override
    public void start(Stage primaryStage) {
        BorderPane root = new BorderPane();
        canvas = new Canvas(900, 700);
        gc = canvas.getGraphicsContext2D();
        Pane canvasPane = new Pane(canvas);
        canvas.widthProperty().bind(canvasPane.widthProperty());
        canvas.heightProperty().bind(canvasPane.heightProperty());

        canvas.widthProperty().addListener(obs -> redraw());
        canvas.heightProperty().addListener(obs -> redraw());
        zoom.addListener(obs -> redraw());

        // controls
        ToggleGroup tg = new ToggleGroup();
        RadioButton rbSelect = new RadioButton("Select/Edit");
        rbSelect.setToggleGroup(tg);
        RadioButton rbDraw = new RadioButton("Draw Wall");
        rbDraw.setToggleGroup(tg);
        RadioButton rbOpen = new RadioButton("Place Opening");
        rbOpen.setToggleGroup(tg);

        rbDraw.setSelected(true);
        modeProp.addListener((o,oldv,newv)->{
            switch(newv) {
                case DRAW_WALL -> rbDraw.setSelected(true);
                case SELECT -> rbSelect.setSelected(true);
                case PLACE_OPENING -> rbOpen.setSelected(true);
            }
        });
        rbSelect.setOnAction(e-> modeProp.set(Mode.SELECT));
        rbDraw.setOnAction(e-> modeProp.set(Mode.DRAW_WALL));
        rbOpen.setOnAction(e-> modeProp.set(Mode.PLACE_OPENING));

        // opening settings
        ComboBox<Opening.Type> openingType = new ComboBox<>(FXCollections.observableArrayList(Opening.Type.values()));
        openingType.getSelectionModel().select(Opening.Type.DOOR);
        Spinner<Double> openingWidth = new Spinner<>(0.6, 2.5, 0.9, 0.1); // meters
        Spinner<Double> openingHeight = new Spinner<>(0.6, 2.5, 2.1, 0.1);

        Button btnDetectRooms = new Button("Detect Rooms");
        TextArea log = new TextArea();
        log.setPrefRowCount(6);

        VBox controls = new VBox(8,
                new HBox(8, rbSelect, rbDraw, rbOpen),
                new Label("Opening Type:"), openingType,
                new Label("Width (m):"), openingWidth,
                new Label("Height (m):"), openingHeight,
                new HBox(8, new Label("Zoom:"), createZoomSlider()),
                new HBox(8, new Button("Clear All") {{ setOnAction(a-> { model.walls.clear(); redraw(); update3D(); }); }} ,
                        new Button("Update 3D") {{ setOnAction(a-> update3D()); }}),
                btnDetectRooms,
                new Label("Log:"),
                log
        );
        controls.setPrefWidth(220);
        controls.setStyle("-fx-padding:8; -fx-background-color: #f3f3f3;");

        // 3D subscene setup
        PerspectiveCamera camera = new PerspectiveCamera(true);
        camera.setTranslateZ(-1000);
        camera.setNearClip(0.1);
        camera.setFarClip(5000);
        camera.setFieldOfView(35);

        threeRoot.getChildren().add(new javafx.scene.PointLight(Color.WHITE));
        sub3D = new SubScene(threeRoot, 600, 400, true, SceneAntialiasing.BALANCED);
        sub3D.setCamera(camera);
        sub3D.setFill(Color.gray(0.95));
        VBox rightPanel = new VBox(8, new Label("3D View (approx)"), sub3D);
        rightPanel.setStyle("-fx-padding:8;");

        HBox center = new HBox(canvasPane, controls, rightPanel);
        HBox.setHgrow(canvasPane, Priority.ALWAYS);
        root.setCenter(center);

        // canvas mouse handlers
        canvas.addEventHandler(MouseEvent.MOUSE_PRESSED, this::onMousePressed);
        canvas.addEventHandler(MouseEvent.MOUSE_RELEASED, this::onMouseReleased);
        canvas.addEventHandler(MouseEvent.MOUSE_DRAGGED, this::onMouseDragged);
        canvas.addEventHandler(MouseEvent.MOUSE_CLICKED, this::onMouseClicked);

        btnDetectRooms.setOnAction(e -> {
            List<List<Point2D>> rooms = detectRooms();
            log.appendText("Detected " + rooms.size() + " rooms\n");
            for (int i=0;i<rooms.size();i++) {
                double areaMeters2 = polygonArea(rooms.get(i)) / (PIXELS_PER_METER*PIXELS_PER_METER);
                log.appendText("Room "+(i+1)+": area=" + String.format("%.2f m²", areaMeters2) + "\n");
            }
            redraw();
        });

        // initial redraw
        redraw();
        update3D();

        Scene scene = new Scene(root, 1400, 760);
        primaryStage.setTitle("Floor Plan Module - JavaFX (demo)");
        primaryStage.setScene(scene);
        primaryStage.show();
    }

    private Node createZoomSlider() {
        Slider slider = new Slider(0.5, 2.0, 1.0);
        slider.valueProperty().bindBidirectional(zoom);
        slider.setPrefWidth(120);
        return slider;
    }

    // === Input handlers ===

    private void onMouseClicked(MouseEvent ev) {
        Point2D p = toModel(ev.getX(), ev.getY());
        p = snapToGridOrEndpoint(p);

        if (ev.getButton() != MouseButton.PRIMARY) return;

        switch (modeProp.get()) {
            case DRAW_WALL -> {
                if (tempStart == null) {
                    tempStart = p;
                } else {
                    // finish wall
                    Wall w = new Wall(tempStart.getX(), tempStart.getY(), p.getX(), p.getY());
                    joinAndAddWall(w);
                    tempStart = null;
                    redraw();
                    update3D();
                }
            }
            case SELECT -> {
                // select nearest wall
                Wall nearest = findNearestWall(p, 10.0 / zoom.get());
                selectedWall.set(nearest);
                redraw();
            }
            case PLACE_OPENING -> {
                Wall target = findNearestWall(p, 10.0 / zoom.get());
                if (target == null) return;
                double dist = target.projectionDistance(p);
                double widthMeters = 0.9;
                double heightMeters = 2.1;
                Opening.Type type = Opening.Type.DOOR;
                Opening op = new Opening(type, widthMeters, heightMeters, dist, PIXELS_PER_METER);
                boolean ok = target.addOpening(op);
                if (!ok) {
                    System.out.println("Opening placement failed due to overlap or out of wall bounds.");
                } else {
                    System.out.println("Added opening on wall " + target.id);
                }
                redraw();
                update3D();
            }
        }
    }

    private void onMousePressed(MouseEvent ev) {
        Point2D p = toModel(ev.getX(), ev.getY());
        p = snapToGridOrEndpoint(p);
        if (modeProp.get() == Mode.SELECT) {
            Double eps = 10.0/zoom.get();
            for (Wall w : model.walls) {
                if (w.start().distance(p) < eps) {
                    draggingEndpoint = true; draggingWall = w; draggingStartEndpoint = true; break;
                }
                if (w.end().distance(p) < eps) {
                    draggingEndpoint = true; draggingWall = w; draggingStartEndpoint = false; break;
                }
            }
        }
    }

    private void onMouseDragged(MouseEvent ev) {
        if (!draggingEndpoint || draggingWall==null) return;
        Point2D p = toModel(ev.getX(), ev.getY());
        p = snapToGridOrEndpoint(p);
        if (draggingStartEndpoint) {
            draggingWall.x1.set(p.getX()); draggingWall.y1.set(p.getY());
        } else {
            draggingWall.x2.set(p.getX()); draggingWall.y2.set(p.getY());
        }
        redraw();
    }

    private void onMouseReleased(MouseEvent ev) {
        if (draggingEndpoint) {
            if (draggingWall != null) {
                autoJoinEndpoints(draggingWall);
            }
        }
        draggingEndpoint = false; draggingWall = null;
    }

    // === Model helpers ===

    private Point2D snapToGridOrEndpoint(Point2D p) {
        double endpointSnap = 10.0 / zoom.get();
        for (Wall w : model.walls) {
            if (w.start().distance(p) < endpointSnap) return w.start();
            if (w.end().distance(p) < endpointSnap) return w.end();
        }
        double gx = Math.round(p.getX() / GRID_SIZE) * GRID_SIZE;
        double gy = Math.round(p.getY() / GRID_SIZE) * GRID_SIZE;
        return new Point2D(gx, gy);
    }

    private void joinAndAddWall(Wall w) {
        w.x1.set(snapToNearEndpoint(w.start()).getX());
        w.y1.set(snapToNearEndpoint(w.start()).getY());
        w.x2.set(snapToNearEndpoint(w.end()).getX());
        w.y2.set(snapToNearEndpoint(w.end()).getY());
        model.walls.add(w);
        autoJoinEndpoints(w);
    }

    private Point2D snapToNearEndpoint(Point2D p) {
        double endpointSnap = 8.0;
        for (Wall w : model.walls) {
            if (w.start().distance(p) < endpointSnap) return w.start();
            if (w.end().distance(p) < endpointSnap) return w.end();
        }
        return p;
    }

    private void autoJoinEndpoints(Wall w) {
        List<Wall> list = model.walls;
        double eps = 0.0001;
        for (Wall other : list) {
            if (other == w) continue;
            if (other.start().distance(w.start()) < eps) { w.x1.bindBidirectional(other.x1); w.y1.bindBidirectional(other.y1); }
            if (other.end().distance(w.start()) < eps)   { w.x1.bindBidirectional(other.x2); w.y1.bindBidirectional(other.y2); }
            if (other.start().distance(w.end()) < eps)   { w.x2.bindBidirectional(other.x1); w.y2.bindBidirectional(other.y1); }
            if (other.end().distance(w.end()) < eps)     { w.x2.bindBidirectional(other.x2); w.y2.bindBidirectional(other.y2); }
        }
    }

    private Wall findNearestWall(Point2D p, double maxDist) {
        Wall best = null; double bestD = Double.MAX_VALUE;
        for (Wall w : model.walls) {
            Point2D a = w.start(), b = w.end();
            double d = pointToSegmentDistance(p, a, b);
            if (d < bestD && d <= maxDist) { bestD = d; best = w; }
        }
        return best;
    }

    private static double pointToSegmentDistance(Point2D p, Point2D a, Point2D b) {
        Point2D ap = p.subtract(a);
        Point2D ab = b.subtract(a);
        double ab2 = ab.dotProduct(ab);
        if (ab2 == 0) return ap.magnitude();
        double t = ap.dotProduct(ab) / ab2;
        t = Math.max(0, Math.min(1, t));
        Point2D proj = a.add(ab.multiply(t));
        return proj.distance(p);
    }

    // === 2D Drawing ===

    private void redraw() {
        double w = canvas.getWidth(), h = canvas.getHeight();
        gc.clearRect(0,0,w,h);
        drawGrid();

        gc.setLineWidth(4 * zoom.get());
        for (Wall wall : model.walls) {
            Point2D s = toView(wall.start()), e = toView(wall.end());
            gc.setStroke(Color.BLACK);
            gc.strokeLine(s.getX(), s.getY(), e.getX(), e.getY());
            gc.setFill(Color.DARKBLUE);
            gc.fillOval(s.getX()-4, s.getY()-4, 8,8);
            gc.fillOval(e.getX()-4, e.getY()-4, 8,8);

            for (Opening op : wall.openings) {
                Point2D dir = wall.dir();
                Point2D center = wall.start().add(dir.multiply(op.distanceFromStart + op.widthPx/2));
                Point2D viewCenter = toView(center);
                double wpx = op.widthPx * zoom.get();
                double hpx = op.heightMeters * PIXELS_PER_METER * zoom.get();
                Point2D p1 = toView(wall.start().add(dir.multiply(op.distanceFromStart)));
                Point2D p2 = toView(wall.start().add(dir.multiply(op.distanceFromStart + op.widthPx)));
                gc.setStroke(Color.RED);
                gc.setLineWidth(3*zoom.get());
                gc.strokeLine(p1.getX(), p1.getY(), p2.getX(), p2.getY());
                gc.setFont(Font.font(10*zoom.get()));
                gc.setFill(Color.DARKRED);
                gc.fillText(op.type.name().substring(0,1), viewCenter.getX()+4, viewCenter.getY()-4);
            }
        }

        if (tempStart != null) {
            Point2D s = toView(tempStart);
            Point2D mouse = toView(getMouseScenePos());
            gc.setStroke(Color.GRAY);
            gc.setLineDashes(6);
            gc.strokeLine(s.getX(), s.getY(), mouse.getX(), mouse.getY());
            gc.setLineDashes(null);
        }

        if (selectedWall.get() != null) {
            Wall wsel = selectedWall.get();
            gc.setStroke(Color.GREEN);
            gc.setLineWidth(6*zoom.get());
            Point2D s = toView(wsel.start()), e = toView(wsel.end());
            gc.strokeLine(s.getX(), s.getY(), e.getX(), e.getY());
        }
    }

    private Point2D getMouseScenePos() {
        return new Point2D(canvas.getWidth()/2, canvas.getHeight()/2);
    }

    private void drawGrid() {
        double w = canvas.getWidth(), h = canvas.getHeight();
        gc.setStroke(Color.web("#e8e8e8"));
        gc.setLineWidth(1);
        double step = GRID_SIZE * zoom.get();
        for (double x = 0; x < w; x += step) gc.strokeLine(x,0,x,h);
        for (double y = 0; y < h; y += step) gc.strokeLine(0,y,w,y);
    }

    // === coordinate transforms ===
    private Point2D toModel(double viewX, double viewY) {
        double vx = viewX / zoom.get();
        double vy = viewY / zoom.get();
        return new Point2D(vx, vy);
    }
    private Point2D toView(Point2D modelP) {
        return new Point2D(modelP.getX() * zoom.get(), modelP.getY() * zoom.get());
    }

    // === 3D creation ===

    private void update3D() {
        threeRoot.getChildren().clear();
        javafx.scene.PointLight light = new javafx.scene.PointLight(Color.WHITE);
        light.setTranslateX(0); light.setTranslateY(-200); light.setTranslateZ(-400);
        threeRoot.getChildren().add(light);

        for (Wall wall : model.walls) {
            Point2D start = wall.start(), end = wall.end();
            Point2D dir = wall.dir();
            double wallThicknessMeters = wall.thickness;
            double wallHeight = wall.height;
            List<Wall.Segment> segs = wall.segmentsExcludingOpenings();
            for (Wall.Segment s : segs) {
                double segMid = (s.from + s.to) / 2.0;
                Point2D center2D = wall.start().add(dir.multiply(segMid));
                double cx = (center2D.getX() / PIXELS_PER_METER);
                double cz = (center2D.getY() / PIXELS_PER_METER);
                double segLenMeters = (s.length() / PIXELS_PER_METER);
                Box box = new Box(segLenMeters * PIXELS_PER_METER, wallHeight * PIXELS_PER_METER, wallThicknessMeters * PIXELS_PER_METER);
                box.setTranslateX(cx * PIXELS_PER_METER - 300);
                box.setTranslateY(-wallHeight * PIXELS_PER_METER/2.0);
                box.setTranslateZ(cz * PIXELS_PER_METER);
                double angle = Math.toDegrees(Math.atan2(dir.getY(), dir.getX()));
                box.setRotationAxis(Rotate.Y_AXIS);
                box.setRotate(-angle);
                PhongMaterial mat = new PhongMaterial(Color.web("#d8d0c8"));
                box.setMaterial(mat);
                threeRoot.getChildren().add(box);
            }
        }

        Box floor = new Box(2000, 4, 2000);
        floor.setTranslateY(2);
        PhongMaterial floorMat = new PhongMaterial(Color.web("#f6f5f2"));
        floor.setMaterial(floorMat);
        floor.setCullFace(CullFace.NONE);
        threeRoot.getChildren().add(floor);
    }

    // === Room detection (simple) ===

    private List<List<Point2D>> detectRooms() {
        Map<Point2D, Set<Point2D>> adj = new HashMap<>(new PointEqMapComparator());
        for (Wall w : model.walls) {
            Point2D a = w.start(), b = w.end();
            Point2D ra = snapEndpointKey(a), rb = snapEndpointKey(b);
            adj.computeIfAbsent(ra, k->new HashSet<>()).add(rb);
            adj.computeIfAbsent(rb, k->new HashSet<>()).add(ra);
        }
        List<List<Point2D>> cycles = new ArrayList<>();
        Set<String> seenCycles = new HashSet<>();

        for (Point2D start : adj.keySet()) {
            Deque<Point2D> path = new ArrayDeque<>();
            dfsCycles(start, start, adj, path, cycles, seenCycles, 0);
        }

        List<List<Point2D>> polygons = cycles.stream()
                .map(list -> list.stream().map(this::snapEndpointKey).collect(Collectors.toList()))
                .filter(poly -> Math.abs(polygonArea(poly)) > 1000)
                .collect(Collectors.toList());
        return polygons;
    }

    private void dfsCycles(Point2D start, Point2D current, Map<Point2D, Set<Point2D>> adj,
                           Deque<Point2D> path, List<List<Point2D>> cycles, Set<String> seen, int depth) {
        if (depth > 12) return;
        path.addLast(current);
        for (Point2D nb : adj.getOrDefault(current, Collections.emptySet())) {
            if (path.size() > 1 && nb.equals(path.get(path.size()-2))) continue;
            if (nb.equals(start) && path.size() >= 3) {
                List<Point2D> cycle = new ArrayList<>(path);
                String key = cycleKey(cycle);
                if (!seen.contains(key)) {
                    seen.add(key);
                    cycles.add(cycle);
                }
            } else if (!path.contains(nb)) {
                dfsCycles(start, nb, adj, path, cycles, seen, depth+1);
            }
        }
        path.removeLast();
    }

    private String cycleKey(List<Point2D> cycle) {
        List<String> coords = cycle.stream()
                .map(p -> String.format("%.1f,%.1f", p.getX(), p.getY()))
                .collect(Collectors.toList());
        String best = String.join(";", coords);
        for (int i=0;i<coords.size();i++) {
            List<String> rot = new ArrayList<>();
            for (int j=0;j<coords.size();j++) rot.add(coords.get((i+j)%coords.size()));
            best = minStr(best, String.join(";", rot));
            Collections.reverse(rot);
            best = minStr(best, String.join(";", rot));
        }
        return best;
    }
    private String minStr(String a, String b) { return a.compareTo(b) < 0 ? a : b; }

    private Point2D snapEndpointKey(Point2D p) {
        double qx = Math.round(p.getX()/1.0)*1.0;
        double qy = Math.round(p.getY()/1.0)*1.0;
        return new Point2D(qx, qy);
    }

    private double polygonArea(List<Point2D> poly) {
        int n = poly.size();
        if (n < 3) return 0;
        double sum = 0;
        for (int i=0;i<n;i++) {
            Point2D a = poly.get(i), b = poly.get((i+1)%n);
            sum += a.getX()*b.getY() - b.getX()*a.getY();
        }
        return Math.abs(sum)/2.0;
    }

    // === utilities ===
    static class PointEqMapComparator extends java.util.HashMap<Point2D, Set<Point2D>> {
        @Override
        public boolean containsKey(Object key) {
            if (!(key instanceof Point2D)) return false;
            for (Point2D p : keySet()) if (equalsPt(p, (Point2D)key)) return true;
            return false;
        }
        private static boolean equalsPt(Point2D a, Point2D b) {
            return Math.abs(a.getX()-b.getX())<0.0001 && Math.abs(a.getY()-b.getY())<0.0001;
        }
    }

    private Point2D toModelFromView(Point2D view) {
        return new Point2D(view.getX() / zoom.get(), view.getY() / zoom.get());
    }

    private double dist(Point2D a, Point2D b) { return a.distance(b); }

    public static void main(String[] args) {
        launch(args);
    }
}
