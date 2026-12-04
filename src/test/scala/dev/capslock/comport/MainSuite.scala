package dev.capslock.comport

class MainSuite extends munit.FunSuite {
  test("fnv1a64 hashes the UTF-8 bytes of the string") {
    assertEquals(fnv1a64(""), 0xcbf29ce484222325L)
    assertEquals(fnv1a64("foobar"), 0x85944171f73967e8L)
    assertEquals(fnv1a64("é"), 0x0ac21707b7181e01L)
  }

  test("allocate rejects input that leaves no valid port range") {
    assert(allocate("/repo", "P", Nil, 10000, 50000).isLeft)
    assertEquals(
      allocate("/repo", "P", List("a", "b"), 10000, 1),
      Left("--range (1) must be at least the number of services (2)")
    )
    assert(allocate("/repo", "P", List("a"), 0, 100).isLeft)
    assert(allocate("/repo", "P", List("a"), 60000, 50000).isLeft)
    assert(allocate("/repo", "P", List("a"), Int.MaxValue, 1).isLeft)
    assert(allocate("/repo", "P", List("a"), 65535, 1).isRight)
  }

  test("allocate turns service names into shell variable names") {
    val ports = allocate("/repo", "P", List("my-app", "db.1"), 10000, 50000)
      .map(_.ports.map(_._1))
    assertEquals(ports, Right(List("P_BASE", "P_MY_APP", "P_DB_1")))
    assertEquals(envName("a😀"), "A_")
    assert(
      allocate("/repo", "P", List("my-app", "MY_APP"), 10000, 50000).isLeft
    )
    assert(allocate("/repo", "P", List("web", "base"), 10000, 50000).isLeft)
  }

  test("allocate accepts only prefixes that keep variable names valid") {
    def prefixOk(prefix: String): Boolean =
      allocate("/repo", prefix, List("a"), 10000, 50000).isRight
    assert(prefixOk("PORT"))
    assert(prefixOk(""))
    assert(!prefixOk("my-app"))
    assert(!prefixOk("1X"))
  }

  test("allocate gives the base and the services consecutive ports") {
    val ports = allocate("/repo", "P", List("a", "b"), 10000, 50000)
      .map(a =>
        a.ports.map(_._2) == List(a.basePort, a.basePort, a.basePort + 1)
      )
    assertEquals(ports, Right(true))
  }

  test(
    "allocate gives extras the ports after the services, under their names"
  ) {
    val alloc = allocate(
      "/repo",
      "P",
      List("web", "db"),
      10000,
      50000,
      List("PORT", "VITE_RUBY_PORT")
    )
    assertEquals(
      alloc.map(a => a.ports.map((n, p) => (n, p - a.basePort))),
      Right(
        List(
          "P_BASE" -> 0,
          "P_WEB" -> 0,
          "P_DB" -> 1,
          "PORT" -> 2,
          "VITE_RUBY_PORT" -> 3
        )
      )
    )
    assertEquals(alloc.map(_.slotCount), Right(50000 / 4))
  }

  test("allocate rejects extras that are invalid or repeat a variable") {
    def extrasOk(extras: String*): Boolean =
      allocate("/repo", "P", List("web"), 10000, 50000, extras.toList).isRight
    assert(extrasOk("vite_port", "_X"))
    assert(!extrasOk("VITE-PORT"))
    assert(!extrasOk("1X"))
    assert(!extrasOk("PORT", "PORT"))
    assert(!extrasOk("P_WEB"))
    assert(!extrasOk("P_BASE"))
    assert(allocate("/repo", "P", List("a"), 10000, 1, List("X")).isLeft)
  }

  test("resolveProjectRoot accepts only existing directories") {
    val repo = os.temp.dir()
    os.makeDir(repo / "x")
    os.write(repo / "file", "")
    try {
      assertEquals(resolveProjectRoot("sub/../x", repo), Right(repo / "x"))
      assertEquals(resolveProjectRoot(repo.toString, os.root), Right(repo))
      assert(resolveProjectRoot("missing", repo).isLeft)
      assert(resolveProjectRoot("", repo).isLeft)
      assert(resolveProjectRoot("file", repo).isLeft)
      assert(resolveProjectRoot("/..", repo).isLeft)
      assert(
        resolveProjectRoot(
          List.fill(repo.segmentCount + 1)("..").mkString("/"),
          repo
        ).isLeft
      )
    } finally os.remove.all(repo)
  }

  test(
    "detectServices reads compose files with merge tags, a BOM or indentation indicators"
  ) {
    val root = os.temp.dir()
    def services(text: String): Option[Either[String, List[String]]] = {
      os.write.over(root / "compose.yaml", text)
      detectServices(root)
    }
    try {
      assertEquals(
        services(
          "services:\n  web:\n    environment: !reset\n    ports: !override\n      - \"80\"\n  db: {}\n"
        ),
        Some(Right(List("db", "web")))
      )
      assertEquals(
        services(
          "services:\n  web:\n    image: !override foo\n    environment:\n      FOO: !reset null\n"
        ),
        Some(Right(List("web")))
      )
      assertEquals(
        services("services:\n  web:\n    x: !!binary aGVsbG8=\n"),
        Some(Right(List("web")))
      )
      assertEquals(
        services("\uFEFFservices:\n  web: {}\n"),
        Some(Right(List("web")))
      )
      assertEquals(
        services(
          "services:\n  web:\n    command: |2\n        a\n      b\n    entrypoint:\n      - >-1\n        x\n  db:\n    image: b\n"
        ),
        Some(Right(List("db", "web")))
      )
      assertEquals(
        services(
          "services:\n  web:\n    deploy:\n      labels:\n        x: |2\n          a\n  db:\n    image: b\n"
        ),
        Some(Right(List("db", "web")))
      )
      // 8 + 2 = 10 does not fit scala-yaml's single digit.
      assertEquals(
        services(
          "services:\n  web:\n    deploy:\n      labels:\n        x: |2\n            a\n\n          b\n        y: 1\n  db:\n    image: b\n"
        ),
        Some(Right(List("db", "web")))
      )
      assertEquals(
        services(
          "services:\n  web:\n    deploy:\n      labels:\n        - |8\r\n                a\r\n  db:\r\n    image: b\r\n"
        ),
        Some(Right(List("db", "web")))
      )
    } finally os.remove.all(root)
  }

  test("detectServices lets written keys override merged ones") {
    val root = os.temp.dir()
    def services(text: String): Option[Either[String, List[String]]] = {
      os.write.over(root / "compose.yaml", text)
      detectServices(root)
    }
    try {
      assertEquals(
        services(
          "x-d: &d\n  services:\n    old: {}\n<<: *d\nservices:\n  web: {}\n"
        ),
        Some(Right(List("web")))
      )
      assertEquals(
        services(
          "x-a: &a\n  services:\n    a1: {}\nx-b: &b\n  services:\n    b1: {}\n<<: [*a, *b]\n"
        ),
        Some(Right(List("a1")))
      )
    } finally os.remove.all(root)
  }

  test("detectServices expands merge keys under services") {
    val root = os.temp.dir()
    os.write(
      root / "compose.yaml",
      "x-a: &a\n  web: {}\nx-b: &b\n  api: {}\nservices:\n  <<: [*a, *b]\n  db: {}\n  w2:\n    <<: *a\n"
    )
    try {
      assertEquals(
        detectServices(root),
        Some(Right(List("api", "db", "w2", "web")))
      )
      os.write.over(root / "compose.yaml", "x-a: &a {}\nservices:\n  <<: *a\n")
      assert(detectServices(root).exists(_.isLeft))
      os.write.over(root / "compose.yaml", "services:\n  <<: x\n  db: {}\n")
      assertEquals(detectServices(root), Some(Right(List("db"))))
    } finally os.remove.all(root)
  }

  test("detectServices treats a directory named compose.yaml as absent") {
    val root = os.temp.dir()
    os.makeDir(root / "compose.yaml")
    try assertEquals(detectServices(root), None)
    finally os.remove.all(root)
  }

  test("Readme.text is the text of README.md") {
    assertEquals(Readme.text, os.read(os.pwd / "README.md"))
  }
}
